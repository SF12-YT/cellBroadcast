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
import android.os.SystemClock
import android.location.LocationManager
import android.provider.Settings
import android.telephony.CellInfo
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Headless receiver service. There is no Activity, launcher entry, or exported command
 * receiver. RemoteSyncWorker is the only component that polls the configured HTTPS host
 * and forwards accepted commands into this service.
 */
class DiagnosticService : Service() {
    companion object {
        const val ACTION_COLLECT = "com.android.cb.action.COLLECT"
        const val EXTRA_REQUEST_ID = "request_id"
        private const val CHANNEL_ID = "cellbroadcast_diagnostics"
        private const val NOTIFICATION_ID = 1201
    }

    private val shuttingDown = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private lateinit var store: DiagnosticLogStore
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "cellBroadcast-worker") }
    @Volatile private var activeFuture: Future<*>? = null
    private var activeRequestId: String? = null

    // Observation-only seams for deterministic lifecycle tests. Production leaves these null.
    @Volatile internal var onWorkerTaskSubmittedForTest: ((Future<*>) -> Unit)? = null
    @Volatile internal var beforeCompletionTransitionHookForTest: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        store = DiagnosticLogStore(applicationContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Cellular diagnostics", NotificationManager.IMPORTANCE_LOW)
            )
        }
        RemoteSyncScheduler.schedule(applicationContext)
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
        val submitted = worker.submit {
            try {
                val reservation = synchronized(lifecycleLock) {
                    if (shuttingDown.get()) null
                    else store.reserve(requestId).also { activeRequestId = requestId }
                } ?: return@submit

                val report = collectReport(requestId, reservation.sequence)
                beforeCompletionTransitionHookForTest?.invoke()

                synchronized(lifecycleLock) {
                    if (shuttingDown.get()) {
                        if (activeRequestId == requestId) {
                            store.transition(requestId, DiagnosticLogStore.ReservationState.ABANDONED)
                        }
                    } else {
                        val saved = store.saveReport(report)
                        check(saved.fileSynced && saved.promoted && saved.readBackVerified &&
                            saved.directorySync != DiagnosticLogStore.DirectorySyncStatus.FAILED
                        ) { "Diagnostic report persistence failed" }
                        store.transition(requestId, DiagnosticLogStore.ReservationState.COMPLETED)
                    }
                    activeRequestId = null
                }
                if (!shuttingDown.get()) RemoteSyncScheduler.enqueueNow(applicationContext)
            } catch (failure: Throwable) {
                synchronized(lifecycleLock) {
                    if (activeRequestId == requestId) {
                        try {
                            val terminal = if (shuttingDown.get()) {
                                DiagnosticLogStore.ReservationState.ABANDONED
                            } else {
                                DiagnosticLogStore.ReservationState.FAILED
                            }
                            store.transition(requestId, terminal)
                        } catch (secondary: Throwable) {
                            failure.addSuppressed(secondary)
                        } finally {
                            activeRequestId = null
                        }
                    }
                }
                if (failure is Error) throw failure
            } finally {
                stopSelfResult(startId)
            }
        }
        activeFuture = submitted
        try {
            // This callback is synchronous on the submitting thread and observes the exact Future.
            onWorkerTaskSubmittedForTest?.invoke(submitted)
        } catch (_: Throwable) {
            // A test observer must never alter production task submission.
        }
        return START_NOT_STICKY
    }

    private fun collectReport(requestId: String, sequence: Long): DiagnosticReport {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val locationEnabled = locationServicesEnabled()
        if (!granted) {
            return DiagnosticReport(
                requestId, sequence, System.currentTimeMillis(), false, locationEnabled, emptyList(),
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
                    "NR:${info.cellIdentity}"
                else -> null
            }
            CellRecord(
                info.javaClass.simpleName,
                identity,
                info.cellSignalStrength.dbm.takeIf { it != Int.MAX_VALUE },
                info.isRegistered,
                (SystemClock.elapsedRealtime() - info.timeStamp / 1_000_000L).takeIf {
                    info.timeStamp > 0L && it >= 0L
                }
            )
        }
        return DiagnosticReport(
            requestId, sequence, System.currentTimeMillis(), true, locationEnabled, records,
            collectionStatus = if (records.isEmpty()) "NO_CELL_INFO_RETURNED"
                else "CELL_INFO_RETURNED_FROM_CACHED_TELEPHONY_SNAPSHOT"
        )
    }

    private fun locationServicesEnabled(): Boolean? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getSystemService(LocationManager::class.java).isLocationEnabled
        } else {
            Settings.Secure.getInt(contentResolver, Settings.Secure.LOCATION_MODE) !=
                Settings.Secure.LOCATION_MODE_OFF
        }
    } catch (_: Exception) {
        null
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("cellBroadcast")
            .setContentText("Collecting requested cellular diagnostics")
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        synchronized(lifecycleLock) {
            shuttingDown.set(true)
            activeRequestId?.let { requestId ->
                try {
                    store.transition(requestId, DiagnosticLogStore.ReservationState.ABANDONED)
                } catch (_: Throwable) {
                    // Leave the durable reservation for startup recovery if teardown cannot persist.
                }
                activeRequestId = null
            }
        }
        worker.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
