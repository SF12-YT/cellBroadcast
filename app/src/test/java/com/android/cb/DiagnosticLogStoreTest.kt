package com.android.cb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class DiagnosticLogStoreTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun reservationSequenceIsMonotonic() {
        val store = DiagnosticLogStore(context)
        assertEquals(1L, store.reserve("first").sequence)
        assertEquals(2L, store.reserve("second").sequence)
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
    fun reportsRemainInLocalQueueUntilAcknowledgementProtocolExists() {
        val store = DiagnosticLogStore(context)
        val report = DiagnosticReport(
            "report-1", 1L, 1000L, false, emptyList(),
            collectionStatus = "CELL_INFO_UNAVAILABLE_PERMISSION_NOT_GRANTED"
        )
        assertTrue(store.saveReport(report).promoted)
        assertEquals(1, store.pendingReports().size)
    }
}
