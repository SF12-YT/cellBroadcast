package com.android.cb

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.telephony.CellInfo
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** Headless receiver service. No exported entry point or UI is provided by this module. */
class DiagnosticService : Service() {
    companion object {
        const val ACTION_COLLECT = "com.android.cb.action.COLLECT"
        const val EXTRA_REQUEST_ID = "request_id"
        private const val CHANNEL_ID = "cellbroadcast_diagnostics"
        private const val NOTIFICATION_ID = 1201
    }

    private val shuttingDown = AtomicBoolean(false)
    private lateinit var store: DiagnosticLogStore
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "cellBroadcast-worker") }
    @Volatile private var activeFuture: Future<*>? = null

    override fun onCreate() {
        super.onCreate()
        store = DiagnosticLogStore(applicationContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Cellular diagnostics", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_COLLECT) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
        if (requestId == null || shuttingDown.get()) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification())
        activeFuture = worker.submit {
            var reserved = false
            try {
                if (shuttingDown.get()) return@submit
                val reservation = store.reserve(requestId)
                reserved = true
                if (shuttingDown.get()) {
                    store.transition(requestId, DiagnosticLogStore.ReservationState.ABANDONED)
                    return@submit
                }
                val report = collectReport(requestId, reservation.sequence)
                store.saveReport(report)
                store.transition(requestId, DiagnosticLogStore.ReservationState.COMPLETED)
            } catch (_: Exception) {
                if (reserved) {
                    try { store.transition(requestId, DiagnosticLogStore.ReservationState.FAILED) }
                    catch (_: Exception) { /* Preserve the durable reservation for later recovery. */ }
                }
            } finally {
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun collectReport(requestId: String, sequence: Long): DiagnosticReport {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            return DiagnosticReport(
                requestId, sequence, System.currentTimeMillis(), false, emptyList(),
                collectionStatus = "CELL_INFO_UNAVAILABLE_PERMISSION_NOT_GRANTED"
            )
        }

        val telephony = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
        val infos: List<CellInfo> = try {
            telephony.allCellInfo.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: RuntimeException) {
            emptyList()
        }

        val records = infos.map { info ->
            val identity = when (info) {
                is android.telephony.CellInfoLte ->
                    "LTE:${info.cellIdentity.ci}:${info.cellIdentity.tac}:${info.cellIdentity.mccString}:${info.cellIdentity.mncString}"
                is android.telephony.CellInfoWcdma ->
                    "WCDMA:${info.cellIdentity.cid}:${info.cellIdentity.lac}"
                is android.telephony.CellInfoGsm ->
                    "GSM:${info.cellIdentity.cid}:${info.cellIdentity.lac}"
                is android.telephony.CellInfoCdma ->
                    "CDMA:${info.cellIdentity.basestationId}:${info.cellIdentity.networkId}"
                is android.telephony.CellInfoNr ->
                    "NR:${info.cellIdentity.nci}:${info.cellIdentity.tac}"
                else -> null
            }
            CellRecord(
                info.javaClass.simpleName,
                identity,
                info.cellSignalStrength.dbm.takeIf { it != Int.MAX_VALUE },
                info.isRegistered
            )
        }
        return DiagnosticReport(
            requestId, sequence, System.currentTimeMillis(), true, records,
            collectionStatus = if (records.isEmpty()) "NO_CELL_INFO_RETURNED" else "CELL_INFO_RETURNED"
        )
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("cellBroadcast")
            .setContentText("Collecting requested cellular diagnostics")
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        shuttingDown.set(true)
        activeFuture?.cancel(false)
        worker.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
