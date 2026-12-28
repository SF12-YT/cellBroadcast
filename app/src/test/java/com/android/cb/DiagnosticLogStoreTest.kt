package com.android.cb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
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

    @Before
    fun clearPersistentStore() {
        File(context.filesDir, "diagnostics").deleteRecursively()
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
        assertTrue(store.saveReport(report).promoted)
        assertEquals(1, store.pendingReports().size)
    }
}
