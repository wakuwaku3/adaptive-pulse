package io.github.wakuwaku3.adaptivepulse.mobile.health

import android.content.Context
import android.util.Log
import io.github.wakuwaku3.adaptivepulse.mobile.diagnostics.SyncDiagnostics
import io.github.wakuwaku3.adaptivepulse.mobile.diagnostics.syncResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.wakuwaku3.adaptivepulse.mobile.settings.PhoneSettingsRepository
import io.github.wakuwaku3.adaptivepulse.mobile.store.DashboardRepository
import io.github.wakuwaku3.adaptivepulse.mobile.sync.PhoneSync
import java.time.LocalDate
import java.time.ZonedDateTime

private const val TAG = "AdaptivePulse"

/**
 * ダッシュボード用のローカル Room キャッシュを更新する worker。
 * 通常同期は「今日 + 過去 7 日」を取り込み、HR/Vital 時系列は当日 + 昨日のみ書き込む。
 * Room 更新後に Firestore へ日次集約を upsert する (機種変対応のため正本を分散)。
 *
 * OS の定期ジョブと前景化時の WorkManager が同じ同期処理を共有する。
 * SessionConfig の restingBpm 自動同期もここで行う (旧 HealthIngestWorker から統合)。
 */
class HealthSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val reason = inputData.getString(KEY_REASON) ?: "unknown"
        return if (HealthSyncEngine(applicationContext).execute(reason, id.toString(), runAttemptCount)) {
            Result.success()
        } else {
            Result.retry()
        }
    }

    companion object {
        const val KEY_REASON = "reason"
    }
}

internal class HealthSyncEngine(private val applicationContext: Context) {
    suspend fun execute(reason: String, id: String, attempt: Int): Boolean {
        SyncDiagnostics.record(applicationContext, "sync_start reason=$reason attempt=$attempt id=$id")
        try {
            val success = withTimeoutOrNull(8 * 60_000L) {
                DashboardSyncManager.syncMutex.withLock { sync(reason, id) }
            } ?: false.also { SyncDiagnostics.record(applicationContext, "sync_timeout reason=$reason id=$id") }
            SyncDiagnostics.record(applicationContext, "sync_end reason=$reason result=${if (success) "success" else "retry"} id=$id")
            return success
        } catch (e: CancellationException) {
            SyncDiagnostics.record(applicationContext, "sync_cancelled reason=$reason id=$id", e)
            throw e
        } catch (e: Exception) {
            SyncDiagnostics.record(applicationContext, "sync_unexpected_failure reason=$reason id=$id", e)
            return false
        }
    }

    private suspend fun sync(reason: String, id: String): Boolean {
        val source = HealthDataSource(applicationContext)
        if (!source.available) {
            SyncDiagnostics.record(applicationContext, "health_connect_unavailable")
            return true
        }
        val granted = source.grantedPermissions()
        if (granted.isEmpty()) {
            SyncDiagnostics.record(applicationContext, "health_permissions_missing")
            return true
        }

        if (reason == "periodic" &&
            HealthDataSource.PERMISSION_BACKGROUND !in granted
        ) {
            SyncDiagnostics.record(applicationContext, "health_background_permission_missing")
            return true
        }

        val today = LocalDate.now()
        SyncDiagnostics.record(applicationContext, "sync_stage id=$id stage=health_read")
        val healthOk = syncResult { runNormalSync(applicationContext, today, id) }
            .onFailure { SyncDiagnostics.record(applicationContext, "health_sync_failed", it) }
            .getOrDefault(false)
        if (!healthOk) SyncDiagnostics.record(applicationContext, "health_read_incomplete")

        // ファイル更新はネットワーク同期に先行させる。
        SyncDiagnostics.record(applicationContext, "sync_stage id=$id stage=export")
        val exportFailed = syncResult { HealthDataExporter(applicationContext).exportToConfiguredLocation() }
            .onFailure { SyncDiagnostics.record(applicationContext, "export_failed", it) }
            .isFailure

        // Firestore は日次集約のみ。Room から派生して upload する (HC 二重読み込みを避ける)。
        // 「今回書いた分」ではなく未反映行の全 flush にすることで、遡及 worker が途中停止した
        // 分の取りこぼしもここ (1h 周期 + 前景化) が拾って回復する
        val repo = DashboardRepository(applicationContext)
        SyncDiagnostics.record(applicationContext, "sync_stage id=$id stage=firestore_flush")
        val fsFailed = repo.flushUnuploaded()
        if (fsFailed > 0) SyncDiagnostics.record(applicationContext, "firestore_flush_failed")
        SyncDiagnostics.record(applicationContext, "sync_stage id=$id stage=session_flush")
        val pendingSessions = PhoneSync.syncPendingSessions(applicationContext)
        if (pendingSessions > 0) SyncDiagnostics.record(applicationContext, "session_flush_failed pending=$pendingSessions")

        SyncDiagnostics.record(applicationContext, "sync_stage id=$id stage=health_write")
        val records = repo.snapshotsAsRecords(DashboardSyncManager.NORMAL_WINDOW_DAYS, today)
        var totalWriteFailed = false
        records.forEach { record ->
            // 自前 TDEE を HC に master として書き戻す (docs/stock/health-data-export.md)。
            // clientRecordId で冪等 upsert なので 8 日窓を毎回回しても積み上がらない
            record.tdeeKcal?.let { tdee ->
                if (!source.writeDailyTotalCalories(LocalDate.parse(record.date), tdee)) totalWriteFailed = true
            }
        }
        if (totalWriteFailed) SyncDiagnostics.record(applicationContext, "health_total_write_failed")
        // 直近の RHR を SessionConfig.restingBpm に反映 (Karvonen 入力として日々変動を吸収)
        SyncDiagnostics.record(applicationContext, "sync_stage id=$id stage=settings")
        syncRestingBpm(records.firstNotNullOfOrNull { it.restingHeartRateBpm })
        // 最新実測体重を SessionConfig.weightKg に反映 (watch のカロリー推定入力。
        // 通常窓に実測が無ければ HC の「最新既知値」まで遡る)
        syncWeightKg(
            records.firstNotNullOfOrNull { it.weightKg }
                ?: source.readLatestWeightKgBefore(ZonedDateTime.now()),
        )

        Log.i(TAG, "sync 完了 (${records.size} days, firestore failed=$fsFailed)")
        return healthOk && fsFailed == 0 && pendingSessions == 0 && !totalWriteFailed && !exportFailed
    }

    private suspend fun syncWeightKg(latestWeightKg: Double?) {
        if (latestWeightKg == null) return
        // SessionConfig の require レンジ (30..250) を外れる値は無視。HC 側の異常値ガード
        if (latestWeightKg !in 30.0..250.0) {
            SyncDiagnostics.record(applicationContext, "health_weight_out_of_range")
            return
        }
        val current = PhoneSettingsRepository(applicationContext).loadDocument().toSessionConfig()
        if (current.weightKg == latestWeightKg) return
        PhoneSync.updateSettingsEverywhere(applicationContext) { it.copy(weightKg = latestWeightKg) }
        Log.i(TAG, "weightKg を HC 値で更新: ${current.weightKg} → $latestWeightKg")
    }

    private suspend fun syncRestingBpm(latestRhr: Int?) {
        if (latestRhr == null) return
        // SessionConfig の require レンジ (30..120) を外れる値は無視。HC 側の異常値ガード
        if (latestRhr !in 30..120) {
            SyncDiagnostics.record(applicationContext, "health_resting_heart_rate_out_of_range")
            return
        }
        val current = PhoneSettingsRepository(applicationContext).loadDocument().toSessionConfig()
        if (current.restingBpm == latestRhr) return
        PhoneSync.updateSettingsEverywhere(applicationContext) { it.copy(restingBpm = latestRhr) }
        Log.i(TAG, "restingBpm を HC 値で更新: ${current.restingBpm} → $latestRhr")
    }

}
