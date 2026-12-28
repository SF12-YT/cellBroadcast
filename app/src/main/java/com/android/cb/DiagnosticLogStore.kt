package com.android.cb

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Persistent receiver-side reservation and report store.
 *
 * Sequence numbers are consumed before reservation persistence. Any incomplete write,
 * including a thrown Error, quarantines further allocation in this process. File fsync,
 * atomic promotion, read-back, and directory fsync are reported independently.
 */
class DiagnosticLogStore(context: Context) {
    enum class ReservationState { RESERVED, COMPLETED, FAILED, ABANDONED }
    enum class DirectorySyncStatus { SYNCED, UNSUPPORTED, FAILED }

    data class Reservation(val requestId: String, val sequence: Long, val state: ReservationState)
    data class PersistenceResult(
        val fileSynced: Boolean,
        val promoted: Boolean,
        val readBackVerified: Boolean,
        val directorySync: DirectorySyncStatus,
        val crashDurableGuarantee: Boolean
    )

    private val directory = File(context.filesDir, "diagnostics").apply { mkdirs() }
    private val lock = ReentrantLock()
    private var allocationQuarantined = false
    private var nextSequence = readSequenceFloor() + 1L

    fun reserve(requestId: String): Reservation = lock.withLock {
        require(requestId.isNotBlank()) { "requestId must not be blank" }
        check(!allocationQuarantined) { "Sequence allocation quarantined after recovery/persistence failure" }
        val target = reservationFile(requestId)
        check(!target.exists()) { "Request ID already has a reservation" }
        check(nextSequence < Long.MAX_VALUE) { "Sequence exhausted" }

        // Consume the number before any persistence operation; never roll it back.
        val reservation = Reservation(requestId, nextSequence++, ReservationState.RESERVED)
        val result = try {
            persistReservation(reservation)
        } catch (failure: Throwable) {
            allocationQuarantined = true
            throw failure
        }
        if (!result.promoted || !result.readBackVerified) {
            allocationQuarantined = true
            throw IllegalStateException("Reservation persistence was incomplete")
        }
        reservation
    }

    fun transition(requestId: String, target: ReservationState): Reservation = lock.withLock {
        require(target != ReservationState.RESERVED) { "Cannot transition back to RESERVED" }
        val current = readReservation(requestId)
            ?: throw IllegalStateException("Unknown reservation: $requestId")
        check(current.state == ReservationState.RESERVED) {
            "Terminal transition rejected: ${current.state} -> $target"
        }
        val updated = current.copy(state = target)
        val result = persistReservation(updated)
        check(result.promoted && result.readBackVerified) { "Reservation transition persistence failed" }
        updated
    }

    fun saveReport(report: DiagnosticReport): PersistenceResult = lock.withLock {
        persistText(File(directory, "${stableFileKey(report.requestId)}.report.json"), report.toJson())
    }

    fun pendingReports(): List<File> = lock.withLock {
        directory.listFiles()?.filter { it.isFile && it.name.endsWith(".report.json") }?.sortedBy { it.name }
            ?: emptyList()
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
            // Never delete the old record before promotion: replacement must be atomic.
            Files.move(
                temp.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
            promoted = true
            verified = target.readText(StandardCharsets.UTF_8) == content
        } catch (_: Exception) {
            // A failed atomic move is not silently downgraded to a non-atomic replacement.
        }
        val dirSync = syncDirectory()
        return PersistenceResult(
            fileSynced, promoted, verified, dirSync,
            fileSynced && promoted && verified && dirSync == DirectorySyncStatus.SYNCED
        )
    }

    private fun syncDirectory(): DirectorySyncStatus = try {
        java.io.RandomAccessFile(directory, "r").use { it.fd.sync() }
        DirectorySyncStatus.SYNCED
    } catch (_: UnsupportedOperationException) {
        DirectorySyncStatus.UNSUPPORTED
    } catch (_: Exception) {
        DirectorySyncStatus.FAILED
    }

    private fun readReservation(requestId: String): Reservation? {
        return try {
            val file = reservationFile(requestId)
            if (!file.isFile) return null
            val json = JSONObject(file.readText(StandardCharsets.UTF_8))
            val reservation = Reservation(
                json.getString("requestId"),
                json.getLong("sequence"),
                ReservationState.valueOf(json.getString("state"))
            )
            if (reservation.requestId != requestId || reservation.sequence <= 0L) null else reservation
        } catch (_: Exception) {
            null
        }
    }

    private fun readSequenceFloor(): Long {
        var floor = 0L
        val files = directory.listFiles()
        if (files == null) {
            if (directory.exists()) allocationQuarantined = true
            return floor
        }
        files.filter { it.name.endsWith(".reservation.json") }.forEach { file ->
            try {
                val json = JSONObject(file.readText(StandardCharsets.UTF_8))
                val sequence = json.getLong("sequence")
                val requestId = json.getString("requestId")
                ReservationState.valueOf(json.getString("state"))
                require(sequence > 0L && requestId.isNotBlank())
                floor = maxOf(floor, sequence)
            } catch (_: Exception) {
                allocationQuarantined = true
            }
        }
        return floor
    }

    private fun reservationFile(requestId: String): File =
        File(directory, "${stableFileKey(requestId)}.reservation.json")

    private fun stableFileKey(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
