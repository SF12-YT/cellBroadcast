package com.android.cb

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Network-constrained, retryable remote sync. The local outbox remains authoritative. */
class RemoteSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val config = try {
            TransportConfig.read(applicationContext)
        } catch (_: IllegalArgumentException) {
            return Result.failure()
        } ?: return Result.success()

        return try {
            val store = DiagnosticLogStore(applicationContext)
            val transport = HttpsRemoteTransport(config)

            // Upload reports first. Only an exact server ACK permits local deletion.
            for (payload in store.pendingReportPayloads()) {
                val report = JSONObject(payload)
                val requestId = report.getString("requestId")
                val sequence = report.getLong("sequence")
                val ack = transport.uploadReport(payload)
                val exactAck = ack.optBoolean("acknowledged", false) &&
                    ack.optString("requestId") == requestId &&
                    ack.optLong("sequence", -1L) == sequence
                if (!exactAck) throw IOException("Host did not acknowledge the exact report")
                val deleted = store.acknowledgeReport(requestId, sequence)
                if (!deleted.deleted) throw IOException("Acknowledged report could not be removed from outbox")
            }

            // A cursor advances only after every returned command has been handed to the service.
            val prefs = applicationContext.getSharedPreferences("cellbroadcast_transport", Context.MODE_PRIVATE)
            val cursor = prefs.getString("command_cursor", null)
            val batch = transport.fetchCommands(cursor)
            for (command in batch.commands) {
                val intent = Intent(applicationContext, DiagnosticService::class.java)
                    .setAction(DiagnosticService.ACTION_COLLECT)
                    .putExtra(DiagnosticService.EXTRA_REQUEST_ID, command.requestId)
                ContextCompat.startForegroundService(applicationContext, intent)
            }
            if (batch.nextCursor != null) {
                check(prefs.edit().putString("command_cursor", batch.nextCursor).commit()) {
                    "Could not persist command cursor"
                }
            }
            Result.success()
        } catch (_: IOException) {
            Result.retry()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

/** Schedules periodic polling and a prompt follow-up after a report is persisted. */
internal object RemoteSyncScheduler {
    private const val UNIQUE_PERIODIC = "cellbroadcast-remote-poll"
    private const val UNIQUE_NOW = "cellbroadcast-remote-sync-now"

    fun schedule(context: Context) {
        if (runCatching { TransportConfig.read(context) }.getOrNull() == null) return
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val periodic = PeriodicWorkRequestBuilder<RemoteSyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, periodic
        )
    }

    fun enqueueNow(context: Context) {
        if (runCatching { TransportConfig.read(context) }.getOrNull() == null) return
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<RemoteSyncWorker>()
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_NOW, androidx.work.ExistingWorkPolicy.REPLACE, request
        )
    }
}
