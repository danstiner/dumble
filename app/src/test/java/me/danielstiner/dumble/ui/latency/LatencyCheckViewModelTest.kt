@file:OptIn(ExperimentalCoroutinesApi::class)

package me.danielstiner.dumble.ui.latency

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.danielstiner.dumble.mumble.net.MumbleEndpoint
import me.danielstiner.dumble.mumble.voice.latency.CheckOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.coroutineContext

class LatencyCheckViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    /** Where the view model runs the check; on the same scheduler as the main dispatcher. */
    private val background = StandardTestDispatcher(dispatcher.scheduler)

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private class Rig(dispatcher: CoroutineDispatcher) {
        /** Runs after the answer, before the run returns. */
        var afterAnswer = {}
        val runs = mutableListOf<Pair<MumbleEndpoint, String>>()
        val ranOn = mutableListOf<ContinuationInterceptor?>()
        val reported = mutableListOf<CheckOutcome>()
        val answer = CompletableDeferred<CheckOutcome>()
        val vm = LatencyCheckViewModel(
            run = { endpoint, fingerprint, progress ->
                runs += endpoint to fingerprint
                ranOn += coroutineContext[ContinuationInterceptor]
                progress("halfway")
                answer.await().also { afterAnswer() }
            },
            report = { reported += it; "report ${reported.size}" },
            dispatcher = dispatcher,
        )
    }

    @Test fun startShowsRunningBeforeItReturnsThenRunsToItsResult() = runTest(dispatcher) {
        val rig = Rig(background)
        rig.vm.start("127.0.0.1", 9, "ab")
        assertEquals(LatencyCheckState.Running("starting"), rig.vm.state.value)
        runCurrent()
        assertEquals(LatencyCheckState.Running("halfway"), rig.vm.state.value)
        // The check paces its sends and decodes capture: not on the main thread.
        assertEquals(listOf<ContinuationInterceptor?>(background), rig.ranOn)
        assertEquals(
            listOf(MumbleEndpoint.parse("127.0.0.1", 9).address to "ab"),
            rig.runs.map { it.first.address to it.second },
        )

        val failed = CheckOutcome.Failed("no server")
        rig.answer.complete(failed)
        runCurrent()
        assertEquals(listOf<CheckOutcome>(failed), rig.reported)
        assertEquals(LatencyCheckState.Done("report 1"), rig.vm.state.value)
    }

    @Test fun aCancelledCheckReportsNothing() = runTest(dispatcher) {
        val rig = Rig(background)
        rig.vm.start("127.0.0.1", 9, "ab")
        runCurrent()
        rig.vm.cancel()
        rig.answer.complete(CheckOutcome.Failed("late"))
        runCurrent()
        assertEquals(emptyList<CheckOutcome>(), rig.reported)
        assertEquals(LatencyCheckState.Running("halfway"), rig.vm.state.value)
    }

    @Test fun aCheckCancelledAsItsRunReturnsReportsNothing() = runTest(dispatcher) {
        val rig = Rig(background)
        rig.afterAnswer = { rig.vm.cancel() }
        rig.vm.start("127.0.0.1", 9, "ab")
        runCurrent()
        rig.answer.complete(CheckOutcome.Failed("late"))
        runCurrent()
        assertEquals(emptyList<CheckOutcome>(), rig.reported)
    }

    @Test fun missingOrBadExtrasAreRefusedWithTheReasonAndNothingRuns() = runTest(dispatcher) {
        for ((host, port, fingerprint, reason) in listOf(
            Args(null, 9, "ab", "missing extra: host"),
            Args("h", 9, null, "missing extra: fingerprint"),
            Args("h", 70000, "ab", "bad extra: port out of range: 70000"),
        )) {
            val rig = Rig(background)
            rig.vm.start(host, port, fingerprint)
            runCurrent()
            assertEquals(emptyList<Any>(), rig.runs.map { it.first.address to it.second })
            assertEquals(listOf<CheckOutcome>(CheckOutcome.Refused(reason)), rig.reported)
            assertEquals(LatencyCheckState.Done("report 1"), rig.vm.state.value)
        }
    }

    private data class Args(
        val host: String?, val port: Int?, val fingerprint: String?, val reason: String,
    )
}
