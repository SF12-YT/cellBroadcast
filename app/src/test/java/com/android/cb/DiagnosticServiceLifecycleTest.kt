package com.android.cb

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class DiagnosticServiceLifecycleTest {
    @Test
    fun destroyBeforeWorkerCompletionLeavesReservationAbandoned() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val enteredCompletionGate = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val submittedFuture = AtomicReference<Future<*>?>()

        val intent = Intent(context, DiagnosticService::class.java)
            .setAction(DiagnosticService.ACTION_COLLECT)
            .putExtra(DiagnosticService.EXTRA_REQUEST_ID, "destroy-race")
        val controller = Robolectric.buildService(DiagnosticService::class.java)
            .withIntent(intent)
            .create()
        val service = controller.get()
        service.beforeCompletionTransitionHookForTest = {
            enteredCompletionGate.countDown()
            check(releaseWorker.await(5, TimeUnit.SECONDS)) { "Timed out waiting to release worker" }
        }
        service.onWorkerTaskSubmittedForTest = { future -> submittedFuture.set(future) }

        try {
            controller.startCommand(0, 1)

            assertTrue("Worker did not reach completion gate", enteredCompletionGate.await(5, TimeUnit.SECONDS))
            assertTrue("Exact submitted Future was not observed", submittedFuture.get() != null)

            // Destruction must win while the worker is paused before its terminal transition.
            controller.destroy()
        } finally {
            releaseWorker.countDown()
        }

        submittedFuture.get()!!.get(5, TimeUnit.SECONDS)

        val store = DiagnosticLogStore(context)
        try {
            store.transition("destroy-race", DiagnosticLogStore.ReservationState.COMPLETED)
            throw AssertionError("A destroyed in-flight request must remain ABANDONED")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("ABANDONED"))
        }
    }
}
