package io.github.wakuwaku3.adaptivepulse.mobile.sync

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import io.github.wakuwaku3.adaptivepulse.core.menu.LibraryDocument
import io.github.wakuwaku3.adaptivepulse.core.strength.StrengthCatalog
import io.github.wakuwaku3.adaptivepulse.core.strength.WorkoutRecord
import io.github.wakuwaku3.adaptivepulse.core.sync.DailyHealthRecord
import io.github.wakuwaku3.adaptivepulse.core.sync.SessionRecord
import io.github.wakuwaku3.adaptivepulse.core.sync.SettingsDocument
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import com.google.android.gms.tasks.Task
import java.io.IOException
import io.github.wakuwaku3.adaptivepulse.mobile.diagnostics.syncResult
import io.github.wakuwaku3.adaptivepulse.mobile.diagnostics.SyncDiagnostics
import com.google.firebase.FirebaseApp
import kotlinx.serialization.json.Json

private const val TAG = "AdaptivePulse"

/**
 * 同期は Firestore SDK で本人 uid 配下を直接読み書きする (docs/stock/sync.md)。
 * 認証は Firebase Auth が暗黙に注入し、Security Rules が uid 一致と LWW を強制する
 * (firestore.rules)。未サインインや Firebase 未設定では関数は null/false を返す。
 */
object FirestoreSync {

    private val json = Json { ignoreUnknownKeys = true }

    private fun logSyncFailure(error: Throwable) {
        syncResult { SyncDiagnostics.record(FirebaseApp.getInstance().applicationContext, "firestore_request_failed", error) }
            .onFailure { Log.e(TAG, "Could not record Firestore failure", it) }
    }

    private fun uid(): String? = syncResult {
        FirebaseAuth.getInstance().currentUser?.uid
    }.onFailure { logSyncFailure(it) }.getOrNull()

    private fun db(): FirebaseFirestore? = syncResult {
        FirebaseFirestore.getInstance()
    }.onFailure { logSyncFailure(it) }.getOrNull()

    private fun userDoc(uid: String) = db()?.collection("users")?.document(uid)

    /** users/{uid} に認証プロバイダを追記する (初回 + プロバイダ追加。サインイン直後に呼ぶ) */
    suspend fun ensureUser(provider: String): Boolean {
        val uid = uid() ?: return false
        val db = db() ?: return false
        val ref = userDoc(uid) ?: return false
        return syncResult {
            db.runTransaction { tx ->
                val snap = tx.get(ref)
                @Suppress("UNCHECKED_CAST")
                val providers =
                    (snap.get("providers") as? List<String>).orEmpty().toMutableSet()
                providers += provider
                val now = System.currentTimeMillis()
                tx.set(
                    ref,
                    mapOf(
                        "providers" to providers.toList().sorted(),
                        "createdAtMs" to (snap.getLong("createdAtMs") ?: now),
                        "updatedAtMs" to now,
                    ),
                )
                null
            }.awaitSync()
            true
        }.onFailure { logSyncFailure(it) }
            .getOrDefault(false)
    }

    suspend fun uploadSession(record: SessionRecord): Boolean {
        val uid = uid() ?: return false
        val ref = userDoc(uid)?.collection("sessions")?.document(record.id) ?: return false
        return syncResult {
            ref.set(
                mapOf(
                    "startedAtMs" to record.startedAtMs,
                    "json" to json.encodeToString(SessionRecord.serializer(), record),
                ),
            ).awaitSync()
            true
        }.onFailure { logSyncFailure(it) }
            .getOrDefault(false)
    }

    suspend fun listSessions(limit: Int = 100): List<SessionRecord>? {
        val uid = uid() ?: return null
        val col = userDoc(uid)?.collection("sessions") ?: return null
        return syncResult {
            col.orderBy("startedAtMs", Query.Direction.DESCENDING)
                .limit(limit.toLong())
                .get().awaitSync().documents
                .mapNotNull { doc ->
                    doc.getString("json")?.let {
                        syncResult {
                            json.decodeFromString(SessionRecord.serializer(), it)
                        }.onFailure { logSyncFailure(it) }.getOrNull()
                    }
                }
        }.onFailure { logSyncFailure(it) }.getOrNull()
    }

    /** 筋トレ記録の upsert。進行中も同一 doc を上書きする (セット入力毎の永続化) */
    suspend fun uploadWorkout(record: WorkoutRecord): Boolean {
        val uid = uid() ?: return false
        val ref = userDoc(uid)?.collection("workouts")?.document(record.id) ?: return false
        return syncResult {
            ref.set(
                mapOf(
                    "startedAtMs" to record.startedAtMs,
                    "json" to json.encodeToString(WorkoutRecord.serializer(), record),
                ),
            ).awaitSync()
            true
        }.onFailure { logSyncFailure(it) }
            .getOrDefault(false)
    }

    /**
     * ジム/トレーニング台帳のバックアップ。分析専用でアプリは読み戻さないため、
     * LWW 拒否 (古い updatedAtMs) もログだけ残して読み直しはしない。
     */
    suspend fun putStrengthCatalog(doc: StrengthCatalog): Boolean {
        val uid = uid() ?: return false
        val ref = userDoc(uid)?.collection("strengthCatalog")?.document("current") ?: return false
        return syncResult {
            ref.set(
                mapOf(
                    "updatedAtMs" to doc.updatedAtMs,
                    "json" to json.encodeToString(StrengthCatalog.serializer(), doc),
                ),
            ).awaitSync()
            true
        }.onFailure { logSyncFailure(it) }
            .getOrDefault(false)
    }

    suspend fun getSettings(): SettingsDocument? {
        val uid = uid() ?: return null
        val ref = userDoc(uid)?.collection("settings")?.document("current") ?: return null
        return syncResult {
            ref.get().awaitSync().getString("json")
                ?.let { json.decodeFromString(SettingsDocument.serializer(), it) }
        }.onFailure { logSyncFailure(it) }.getOrNull()
    }

    /**
     * LWW で設定を書く。Rules が「updatedAtMs が現値より大」のときだけ通すため、
     * 書き込み拒否 = 自分が古い → サーバ値を読み直して呼び出し側に返す。
     * 通信失敗時は null。
     */
    suspend fun putSettings(doc: SettingsDocument): SettingsDocument? {
        val uid = uid() ?: return null
        val ref = userDoc(uid)?.collection("settings")?.document("current") ?: return null
        val putResult = syncResult {
            ref.set(
                mapOf(
                    "updatedAtMs" to doc.updatedAtMs,
                    "json" to json.encodeToString(SettingsDocument.serializer(), doc),
                ),
            ).awaitSync()
        }
        if (putResult.isSuccess) return doc
        putResult.exceptionOrNull()?.let(::logSyncFailure)
        Log.i(TAG, "設定の書き込み失敗 (LWW 拒否含む) → サーバ値を読み直す")
        return syncResult {
            ref.get().awaitSync().getString("json")
                ?.let { json.decodeFromString(SettingsDocument.serializer(), it) }
        }.onFailure { logSyncFailure(it) }.getOrNull()
    }

    suspend fun getLibrary(): LibraryDocument? {
        val uid = uid() ?: return null
        val ref = userDoc(uid)?.collection("library")?.document("current") ?: return null
        return syncResult {
            ref.get().awaitSync().getString("json")
                ?.let { json.decodeFromString(LibraryDocument.serializer(), it) }
        }.onFailure { logSyncFailure(it) }.getOrNull()
    }

    /** LWW でライブラリを書く。settings/current と同じ規約 (拒否 = 自分が古い → 読み直し) */
    suspend fun putLibrary(doc: LibraryDocument): LibraryDocument? {
        val uid = uid() ?: return null
        val ref = userDoc(uid)?.collection("library")?.document("current") ?: return null
        val putResult = syncResult {
            ref.set(
                mapOf(
                    "updatedAtMs" to doc.updatedAtMs,
                    "json" to json.encodeToString(LibraryDocument.serializer(), doc),
                ),
            ).awaitSync()
        }
        if (putResult.isSuccess) return doc
        putResult.exceptionOrNull()?.let(::logSyncFailure)
        Log.i(TAG, "ライブラリの書き込み失敗 (LWW 拒否含む) → サーバ値を読み直す")
        return syncResult {
            ref.get().awaitSync().getString("json")
                ?.let { json.decodeFromString(LibraryDocument.serializer(), it) }
        }.onFailure { logSyncFailure(it) }.getOrNull()
    }

    /**
     * Health Connect から取り込んだ 1 日分を upsert する。doc id を `record.date` 固定に
     * することで「同じ日付の上書き」になり、初回 back-fill と日次同期で重複が出ない。
     *
     * `record.isEmpty` (= `date` 以外全 null) のときは既定で書き込まない。読み取り失敗時の
     * 空マーカーで、過去に正しく入っていた doc を null で潰してしまうため。
     * [allowEmpty] = true は「クリーン読みで HC にデータが無いと確証済み」の呼び出し専用で、
     * HC 側で削除されたデータの伝播として空上書きを許す。
     */
    suspend fun upsertDailyHealth(record: DailyHealthRecord, allowEmpty: Boolean = false): Boolean {
        if (record.isEmpty && !allowEmpty) {
            Log.i(TAG, "dailyMetrics 空レコードは skip: ${record.date}")
            return true
        }
        val uid = uid() ?: return false
        val ref = userDoc(uid)?.collection("dailyMetrics")?.document(record.date) ?: return false
        return syncResult {
            ref.set(
                mapOf(
                    "date" to record.date,
                    "json" to json.encodeToString(DailyHealthRecord.serializer(), record),
                ),
            ).awaitSync()
            true
        }.onFailure { logSyncFailure(it) }
            .getOrDefault(false)
    }

    /** [from] 〜 [to] (inclusive, ISO YYYY-MM-DD) の dailyMetrics を取得 */
    suspend fun listDailyHealth(from: String, to: String): List<DailyHealthRecord>? {
        val uid = uid() ?: return null
        val col = userDoc(uid)?.collection("dailyMetrics") ?: return null
        return syncResult {
            col.whereGreaterThanOrEqualTo("date", from)
                .whereLessThanOrEqualTo("date", to)
                .get().awaitSync().documents
                .mapNotNull { doc ->
                    doc.getString("json")?.let {
                        syncResult {
                            json.decodeFromString(DailyHealthRecord.serializer(), it)
                        }.onFailure { logSyncFailure(it) }.getOrNull()
                    }
                }
        }.onFailure { logSyncFailure(it) }.getOrNull()
    }
}

private suspend fun <T> Task<T>.awaitSync(): T {
    val result = withTimeoutOrNull(20_000L) { Pair(Unit, await()) }
        ?: throw IOException("Firestore request timed out")
    return result.second
}
