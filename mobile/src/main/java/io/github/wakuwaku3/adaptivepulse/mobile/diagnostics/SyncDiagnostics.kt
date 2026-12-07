package io.github.wakuwaku3.adaptivepulse.mobile.diagnostics

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.Instant
import kotlinx.coroutines.CancellationException

/** Local diagnostic records intentionally exclude health data, account IDs and exception messages. */
object SyncDiagnostics {
    private const val TAG = "AdaptivePulse"
    private val lock = Any()

    fun record(context: Context, event: String, error: Throwable? = null) {
        val detail = error?.let { e ->
            " ${e.javaClass.name}" + (if (e is com.google.firebase.firestore.FirebaseFirestoreException) " code=${e.code}" else "") + " " + e.stackTrace.take(12).joinToString(" ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
        }.orEmpty()
        val line = "${Instant.now()} $event$detail\n"
        Log.i(TAG, line.trimEnd())
        synchronized(lock) {
            try {
                DiagnosticFiles(File(context.applicationContext.filesDir, "sync-diagnostics"))
                    .append(LocalDate.now(ZoneOffset.UTC), line)
            } catch (e: Exception) {
                Log.e(TAG, "Could not persist sync diagnostics", e)
            }
        }
    }

    fun export(context: Context): File = synchronized(lock) {
        DiagnosticFiles(File(context.filesDir, "sync-diagnostics"))
            .export(File(context.cacheDir, "exports/sync-diagnostics.txt"))
    }
}

inline fun <T> syncResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
