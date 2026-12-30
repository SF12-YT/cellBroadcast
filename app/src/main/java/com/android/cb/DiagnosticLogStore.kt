package com.android.cb

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.FileNotFoundException
import java.io.SyncFailedException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Durable receiver-side reservations and reports with fail-closed startup recovery. */
class DiagnosticLogStore(context: Context) {
    enum class ReservationState { RESERVED, COMPLETED, FAILED, ABANDONED }
    enum class DirectorySyncStatus { SYNCED, UNSUPPORTED, FAILED }
    enum class RecoveryStatus { SUCCESS, DEGRADED, FAILED }

    data class RecoveryResult(
        val status: RecoveryStatus,
        val sequenceFloor: Long,
        val recoveredReservations: Int,
        val discardedStagingFiles: Int,
        val retainedOrphanStagingFiles: Int,
        val details: List<String>
    )
    data class Reservation(val requestId: String, val sequence: Long, val state: ReservationState)
    data class PersistenceResult(
        val fileSynced: Boolean, val promoted: Boolean, val readBackVerified: Boolean,
        val directorySync: DirectorySyncStatus, val crashDurableGuarantee: Boolean
    )

    private val directory = File(context.filesDir, "diagnostics")
    private val lock = ReentrantLock()
    private var allocationQuarantined = false
    private var nextSequence = 1L

    @Volatile
    var recoveryResult = RecoveryResult(RecoveryStatus.FAILED, 0L, 0, 0, 0,
        listOf("Recovery has not run"))
        private set

    init {
        if ((!directory.exists() && !directory.mkdirs()) || !directory.isDirectory) {
            allocationQuarantined = true
            recoveryResult = recoveryResult.copy(details = listOf("Diagnostics directory unavailable"))
        } else {
            recoveryResult = recoverStartupState()
            allocationQuarantined = recoveryResult.status != RecoveryStatus.SUCCESS
            nextSequence = if (recoveryResult.sequenceFloor == Long.MAX_VALUE) {
                allocationQuarantined = true
                Long.MAX_VALUE
            } else recoveryResult.sequenceFloor + 1L
        }
    }

    fun reserve(requestId: String): Reservation = lock.withLock {
        require(requestId.isNotBlank()) { "requestId must not be blank" }
        check(!allocationQuarantined) { "Sequence allocation quarantined: startup recovery was not successful" }
        val target = reservationFile(requestId)
        check(!target.exists()) { "Request ID already has a reservation" }
        check(nextSequence < Long.MAX_VALUE) { "Sequence exhausted" }
        val reservation = Reservation(requestId, nextSequence++, ReservationState.RESERVED)
        val result = try { persistReservation(reservation) } catch (failure: Throwable) {
            allocationQuarantined = true
            throw failure
        }
        if (!result.fileSynced || !result.promoted || !result.readBackVerified ||
            result.directorySync == DirectorySyncStatus.FAILED
        ) {
            allocationQuarantined = true
            throw IllegalStateException("Reservation persistence failed")
        }
        reservation
    }

    fun transition(requestId: String, target: ReservationState): Reservation = lock.withLock {
        require(target != ReservationState.RESERVED) { "Cannot transition back to RESERVED" }
        val current = readReservation(requestId)
            ?: throw IllegalStateException("Unknown or corrupt reservation: $requestId")
        check(current.state == ReservationState.RESERVED) {
            "Terminal transition rejected: ${current.state} -> $target"
        }
        val updated = current.copy(state = target)
        val result = persistReservation(updated)
        check(result.fileSynced && result.promoted && result.readBackVerified &&
            result.directorySync != DirectorySyncStatus.FAILED
        ) { "Reservation transition persistence failed" }
        updated
    }

    fun saveReport(report: DiagnosticReport): PersistenceResult = lock.withLock {
        persistText(reportFile(report.requestId), report.toJson())
    }

    fun pendingReports(): List<File> = lock.withLock {
        directory.listFiles()?.filter { it.isFile && it.name.endsWith(".report.json") }?.sortedBy { it.name }
            ?: emptyList()
    }

    data class AcknowledgementResult(
        val deleted: Boolean,
        val directorySync: DirectorySyncStatus,
        val crashDurableGuarantee: Boolean
    )

    /**
     * Remove a report only after the host has acknowledged the exact request and sequence.
     * A mismatched or missing report is never deleted.
     */
    fun acknowledgeReport(requestId: String, sequence: Long): AcknowledgementResult = lock.withLock {
        require(requestId.isNotBlank()) { "requestId must not be blank" }
        require(sequence > 0L) { "sequence must be positive" }
        val target = reportFile(requestId)
        if (!target.isFile) {
            return@withLock AcknowledgementResult(false, DirectorySyncStatus.UNSUPPORTED, false)
        }
        val matches = try {
            val json = JSONObject(target.readText(StandardCharsets.UTF_8))
            json.getString("requestId") == requestId && json.getLong("sequence") == sequence
        } catch (_: Exception) {
            false
        }
        if (!matches || !target.delete()) {
            return@withLock AcknowledgementResult(false, DirectorySyncStatus.UNSUPPORTED, false)
        }
        val sync = syncDirectory()
        AcknowledgementResult(true, sync, sync == DirectorySyncStatus.SYNCED)
    }

    /** Snapshot report payloads for a transport worker; files remain queued until ACK. */
    fun pendingReportPayloads(): List<String> = lock.withLock {
        pendingReports().map { it.readText(StandardCharsets.UTF_8) }
    }

    private fun recoverStartupState(): RecoveryResult {
        val details = mutableListOf<String>()
        val files = directory.listFiles() ?: return RecoveryResult(
            RecoveryStatus.FAILED, 0L, 0, 0, 0, listOf("Directory enumeration failed")
        )
        var floor = 0L
        var recovered = 0
        var discarded = 0
        var orphans = 0
        var degraded = false
        val sequences = mutableSetOf<Long>()

        for (file in files.filter { it.isFile && it.name.endsWith(".reservation.json") }) {
            try {
                val json = JSONObject(file.readText(StandardCharsets.UTF_8))
                val id = json.getString("requestId")
                val sequence = json.getLong("sequence")
                val state = ReservationState.valueOf(json.getString("state"))
                require(id.isNotBlank() && sequence > 0L)
                require(file.name == "${stableFileKey(id)}.reservation.json")
                if (!sequences.add(sequence)) {
                    degraded = true
                    details += "Duplicate sequence $sequence"
                }
                floor = maxOf(floor, sequence)
                if (state == ReservationState.RESERVED) {
                    val result = persistReservation(Reservation(id, sequence, ReservationState.ABANDONED))
                    if (result.fileSynced && result.promoted && result.readBackVerified &&
                        result.directorySync != DirectorySyncStatus.FAILED
                    ) recovered++
                    else {
                        degraded = true
                        details += "Could not persist ABANDONED state for $id"
                    }
                }
            } catch (_: Exception) {
                degraded = true
                details += "Invalid reservation record: ${file.name}"
            }
        }

        for (stage in files.filter { it.isFile && it.name.endsWith(".stage.tmp") }) {
            val targetName = stage.name.removeSuffix(".stage.tmp")
            if (File(directory, targetName).isFile) {
                if (stage.delete()) discarded++ else {
                    degraded = true
                    details += "Could not remove obsolete stage: ${stage.name}"
                }
            } else {
                // Never promote or delete an orphan: its write completion is ambiguous.
                orphans++
                degraded = true
                details += "Orphan stage retained: ${stage.name}"
                if (targetName.endsWith(".reservation.json")) {
                    try {
                        val stagedSequence = JSONObject(stage.readText(StandardCharsets.UTF_8)).getLong("sequence")
                        if (stagedSequence > 0L) floor = maxOf(floor, stagedSequence)
                    } catch (_: Exception) { /* Preserve ambiguous evidence and quarantine allocation. */ }
                }
            }
        }
        return RecoveryResult(
            if (degraded) RecoveryStatus.DEGRADED else RecoveryStatus.SUCCESS,
            floor, recovered, discarded, orphans, details
        )
    }

    private fun persistReservation(value: Reservation): PersistenceResult {
        val json = JSONObject().apply {
            put("requestId", value.requestId)
            put("sequence", value.sequence)
            put("state", value.state.name)
        }.toString()
        return persistText(reservationFile(value.requestId), json)
    }

    private fun persistText(target: File, content: String): PersistenceResult {
        val temp = File(directory, target.name + ".stage.tmp")
        var fileSynced = false
        var promoted = false
        var verified = false
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(content.toByteArray(StandardCharsets.UTF_8))
                stream.flush()
                stream.fd.sync()
                fileSynced = true
            }
            Files.move(temp.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            promoted = true
            verified = target.readText(StandardCharsets.UTF_8) == content
        } catch (_: Exception) {
            // Do not downgrade a failed atomic promotion to a non-atomic replacement.
        }
        val dirSync = syncDirectory()
        return PersistenceResult(fileSynced, promoted, verified, dirSync,
            fileSynced && promoted && verified && dirSync == DirectorySyncStatus.SYNCED)
    }

    private fun syncDirectory(): DirectorySyncStatus = try {
        java.io.RandomAccessFile(directory, "r").use { it.fd.sync() }
        DirectorySyncStatus.SYNCED
    } catch (_: UnsupportedOperationException) {
        DirectorySyncStatus.UNSUPPORTED
    } catch (_: SyncFailedException) {
        // Some filesystems and host test environments cannot fsync a directory descriptor.
        DirectorySyncStatus.UNSUPPORTED
    } catch (_: FileNotFoundException) {
        // Java host runtimes may not expose directory descriptors through RandomAccessFile.
        DirectorySyncStatus.UNSUPPORTED
    } catch (_: Exception) {
        DirectorySyncStatus.FAILED
    }

    private fun readReservation(requestId: String): Reservation? {
        return try {
            val file = reservationFile(requestId)
            if (!file.isFile) return null
            val json = JSONObject(file.readText(StandardCharsets.UTF_8))
            val value = Reservation(
                json.getString("requestId"), json.getLong("sequence"),
                ReservationState.valueOf(json.getString("state"))
            )
            if (value.requestId == requestId && value.sequence > 0L) value else null
        } catch (_: Exception) { null }
    }

    private fun reservationFile(requestId: String) =
        File(directory, "${stableFileKey(requestId)}.reservation.json")

    private fun reportFile(requestId: String) =
        File(directory, "${stableFileKey(requestId)}.report.json")

    private fun stableFileKey(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
