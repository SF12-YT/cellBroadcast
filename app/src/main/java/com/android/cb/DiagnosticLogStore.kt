package com.android.cb

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Persistent receiver-side reservation and report store.
 *
 * Sequence numbers are consumed before reservation persistence. An incomplete reservation
 * write quarantines further allocation in this process instead of risking sequence reuse.
 * File fsync, promotion, read-back, and directory fsync are reported independently.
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
        check(nextSequence < Long.MAX_VALUE) { "Sequence exhausted" }
        val reservation = Reservation(requestId, nextSequence++, ReservationState.RESERVED)
        val result = persistReservation(reservation)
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
        persistText(File(directory, "${safeName(report.requestId)}.report.json"), report.toJson())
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
        return persistText(File(directory, "${safeName(value.requestId)}.reservation.json"), json)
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
            if (target.exists() && !target.delete()) throw IllegalStateException("Could not replace record")
            if (!temp.renameTo(target)) throw IllegalStateException("Could not promote staged record")
            promoted = true
            verified = target.readText(StandardCharsets.UTF_8) == content
        } catch (_: Exception) {
            // The structured result reports the failed persistence stage.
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

    private fun readReservation(requestId: String): Reservation? = try {
        val file = File(directory, "${safeName(requestId)}.reservation.json")
        if (!file.isFile) return null
        val json = JSONObject(file.readText(StandardCharsets.UTF_8))
        Reservation(
            json.getString("requestId"),
            json.getLong("sequence"),
            ReservationState.valueOf(json.getString("state"))
        )
    } catch (_: Exception) {
        null
    }

    private fun readSequenceFloor(): Long {
        var floor = 0L
        val files = directory.listFiles()
        if (files == null && directory.exists()) {
            allocationQuarantined = true
            return floor
        }
        files?.filter { it.name.endsWith(".reservation.json") }?.forEach { file ->
            try {
                floor = maxOf(floor, JSONObject(file.readText(StandardCharsets.UTF_8)).getLong("sequence"))
            } catch (_: Exception) {
                allocationQuarantined = true
            }
        }
        return floor
    }

    private fun safeName(value: String): String =
        value.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
            .joinToString("").take(100).ifBlank { "request" }
}
