package com.android.cb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class DiagnosticLogStoreTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val directory: File get() = File(context.filesDir, "diagnostics")

    @Before
    fun clearPersistentStore() {
        directory.deleteRecursively()
    }

    @Test
    fun reservationSequenceIsMonotonic() {
        val store = DiagnosticLogStore(context)
        assertEquals(1L, store.reserve("first").sequence)
        assertEquals(2L, store.reserve("second").sequence)
    }

    @Test
    fun sequenceFloorSurvivesStoreRecreation() {
        assertEquals(1L, DiagnosticLogStore(context).reserve("before-restart").sequence)
        assertEquals(2L, DiagnosticLogStore(context).reserve("after-restart").sequence)
    }

    @Test
    fun duplicateRequestIdCannotOverwriteReservation() {
        val store = DiagnosticLogStore(context)
        store.reserve("same-id")
        try {
            store.reserve("same-id")
            throw AssertionError("Duplicate request ID must be rejected")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("already has a reservation"))
        }
    }

    @Test
    fun terminalReservationCannotBeOverwritten() {
        val store = DiagnosticLogStore(context)
        store.reserve("terminal")
        store.transition("terminal", DiagnosticLogStore.ReservationState.COMPLETED)
        try {
            store.transition("terminal", DiagnosticLogStore.ReservationState.FAILED)
            throw AssertionError("Expected terminal transition rejection")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("Terminal transition rejected"))
        }
    }

    @Test
    fun reportIsPersistedInPendingQueue() {
        val store = DiagnosticLogStore(context)
        val report = DiagnosticReport(
            "report-1", 1L, 1000L, false, null, emptyList(),
            collectionStatus = "CELL_INFO_UNAVAILABLE_PERMISSION_NOT_GRANTED"
        )
        val result = store.saveReport(report)
        assertTrue(result.promoted)
        assertTrue(result.readBackVerified)
        assertEquals(1, store.pendingReports().size)
    }

    @Test
    fun reportRemainsQueuedUntilExactHostAcknowledgement() {
        val store = DiagnosticLogStore(context)
        val report = DiagnosticReport(
            "ack-me", 7L, 2000L, false, null, emptyList(),
            collectionStatus = "CELL_INFO_UNAVAILABLE_PERMISSION_NOT_GRANTED"
        )
        store.saveReport(report)

        assertEquals(1, store.pendingReports().size)
        assertEquals(1, store.pendingReportPayloads().size)

        val mismatch = store.acknowledgeReport("ack-me", 8L)
        assertFalse(mismatch.deleted)
        assertEquals(1, store.pendingReports().size)

        val acknowledged = store.acknowledgeReport("ack-me", 7L)
        assertTrue(acknowledged.deleted)
        assertTrue(store.pendingReports().isEmpty())

        val duplicateAck = store.acknowledgeReport("ack-me", 7L)
        assertFalse(duplicateAck.deleted)
    }

    @Test
    fun acknowledgementCannotDeleteAnotherRequestsReport() {
        val store = DiagnosticLogStore(context)
        store.saveReport(
            DiagnosticReport(
                "owner", 3L, 3000L, false, null, emptyList(),
                collectionStatus = "NO_CELL_INFO_RETURNED"
            )
        )

        assertFalse(store.acknowledgeReport("different-request", 3L).deleted)
        assertEquals(1, store.pendingReports().size)
    }

    @Test
    fun reservedRequestIsAbandonedDuringStartupRecovery() {
        DiagnosticLogStore(context).reserve("interrupted")
        val recovered = DiagnosticLogStore(context)

        assertEquals(DiagnosticLogStore.RecoveryStatus.SUCCESS, recovered.recoveryResult.status)
        assertEquals(1, recovered.recoveryResult.recoveredReservations)
        try {
            recovered.transition("interrupted", DiagnosticLogStore.ReservationState.COMPLETED)
            throw AssertionError("A recovered reservation must no longer be RESERVED")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("Terminal transition rejected"))
        }
    }

    @Test
    fun corruptReservationDegradesRecoveryAndBlocksAllocation() {
        directory.mkdirs()
        File(directory, "${fileKey("corrupt")}.reservation.json").writeText("{broken")

        val recovered = DiagnosticLogStore(context)
        assertEquals(DiagnosticLogStore.RecoveryStatus.DEGRADED, recovered.recoveryResult.status)
        assertAllocationQuarantined(recovered)
    }

    @Test
    fun duplicateSequencesDegradeRecoveryAndBlockAllocation() {
        directory.mkdirs()
        writeReservation("one", 4L, "COMPLETED")
        writeReservation("two", 4L, "COMPLETED")

        val recovered = DiagnosticLogStore(context)
        assertEquals(DiagnosticLogStore.RecoveryStatus.DEGRADED, recovered.recoveryResult.status)
        assertTrue(recovered.recoveryResult.details.any { it.contains("Duplicate sequence 4") })
        assertAllocationQuarantined(recovered)
    }

    @Test
    fun orphanStageIsRetainedAndAllocationIsQuarantined() {
        directory.mkdirs()
        val stage = File(directory, "${fileKey("orphan")}.reservation.json.stage.tmp")
        stage.writeText(reservationJson("orphan", 9L, "RESERVED"))

        val recovered = DiagnosticLogStore(context)
        assertEquals(DiagnosticLogStore.RecoveryStatus.DEGRADED, recovered.recoveryResult.status)
        assertEquals(1, recovered.recoveryResult.retainedOrphanStagingFiles)
        assertTrue(stage.isFile)
        assertAllocationQuarantined(recovered)
    }

    @Test
    fun obsoleteStageIsDiscardedWhenTargetAlreadyExists() {
        directory.mkdirs()
        val key = fileKey("already-written")
        File(directory, "$key.reservation.json").writeText(
            reservationJson("already-written", 3L, "COMPLETED")
        )
        val stage = File(directory, "$key.reservation.json.stage.tmp")
        stage.writeText(reservationJson("already-written", 3L, "RESERVED"))

        val recovered = DiagnosticLogStore(context)
        assertEquals(DiagnosticLogStore.RecoveryStatus.SUCCESS, recovered.recoveryResult.status)
        assertEquals(1, recovered.recoveryResult.discardedStagingFiles)
        assertFalse(stage.exists())
    }

    @Test
    fun recoveredSequenceFloorPreventsSequenceReuse() {
        directory.mkdirs()
        writeReservation("older-request", 12L, "COMPLETED")

        val recovered = DiagnosticLogStore(context)
        assertEquals(13L, recovered.reserve("new-request").sequence)
    }

    private fun assertAllocationQuarantined(store: DiagnosticLogStore) {
        try {
            store.reserve("must-not-allocate")
            throw AssertionError("Allocation must be blocked after degraded recovery")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("quarantined"))
        }
    }

    private fun writeReservation(requestId: String, sequence: Long, state: String) {
        directory.mkdirs()
        File(directory, "${fileKey(requestId)}.reservation.json")
            .writeText(reservationJson(requestId, sequence, state))
    }

    private fun reservationJson(requestId: String, sequence: Long, state: String): String =
        JSONObject().put("requestId", requestId).put("sequence", sequence).put("state", state).toString()

    private fun fileKey(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
