package me.danielstiner.dumble

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.ParcelFileDescriptor
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.danielstiner.dumble.ui.latency.LatencyCheckActivity
import me.danielstiner.dumble.ui.latency.LatencyCheckState
import me.danielstiner.dumble.ui.latency.LatencyCheckViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Nothing listens on port 9, so a check aimed there fails fast at connect. */
class LatencyCheckActivityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val pkg = instrumentation.targetContext.packageName

    @Before fun clearLog() {
        shell("logcat -c")
    }

    @Test fun theShellIsAdmittedThroughTheGuardAndTheCheckRunsToAResult() {
        val started = instrumentation.addMonitor(ACTIVITY, null, false)
        val out = shell(
            "am start -W --activity-clear-task -n $pkg/$ACTIVITY " +
                "--es host 127.0.0.1 --ei port 9 --es fingerprint 00",
        )
        try {
            assertTrue(out, "Status: ok" in out)
            awaitReports(1)
        } finally {
            started.waitForActivityWithTimeout(10_000)
                ?.let { instrumentation.runOnMainSync(it::finish) }
            instrumentation.removeMonitor(started)
        }
    }

    /** The shell can start any exported activity, and a test launches from the app's own uid:
     *  neither run shows the guard is there. */
    @Test fun theManifestGuardsThePageAndKeepsItOutOfRecentsAndTheAppsTask() {
        val activity = instrumentation.targetContext.packageManager
            .getActivityInfo(ComponentName(pkg, ACTIVITY), 0)
        assertEquals(Manifest.permission.DUMP, activity.permission)
        assertTrue(activity.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        assertNull(activity.taskAffinity)
    }

    @Test fun recreatingTheActivityDoesNotStartASecondCheck() {
        val intent = Intent().setClassName(pkg, ACTIVITY)
            .putExtra("host", "127.0.0.1").putExtra("port", 9).putExtra("fingerprint", "00")
        ActivityScenario.launch<LatencyCheckActivity>(intent).use { scenario ->
            var check: LatencyCheckViewModel? = null
            scenario.onActivity {
                check = ViewModelProvider(it)[LatencyCheckViewModel::class.java]
            }
            runBlocking {
                withTimeout(60.seconds) { check!!.state.first { it is LatencyCheckState.Done } }
            }
            scenario.recreate()
            // A second start would publish Running synchronously in onCreate, before recreate
            // returns.
            scenario.onActivity {
                val state = ViewModelProvider(it)[LatencyCheckViewModel::class.java].state.value
                assertTrue("$state", state is LatencyCheckState.Done)
            }
        }
    }

    /** A is held inside its connect; B replaces it and C replaces B. B's and C's reports say
     *  their connects were refused; one from A would not, and would be logged before C's. */
    @Test fun aCheckReplacedByAnotherLogsNoResult() {
        val started = instrumentation.addMonitor(ACTIVITY, null, false)
        try {
            ServerSocket(0).use { server ->
                server.soTimeout = 60_000
                startCheck(server.localPort)
                server.accept().use {
                    startCheck(9)
                    awaitReports(1, REFUSED)
                    startCheck(9)
                    awaitReports(2, REFUSED)
                    assertEquals(2, reports())
                }
            }
        } finally {
            started.waitForActivityWithTimeout(10_000)
                ?.let { instrumentation.runOnMainSync(it::finish) }
            instrumentation.removeMonitor(started)
        }
    }

    private fun startCheck(port: Int) {
        val out = shell(
            "am start -W --activity-clear-task -n $pkg/$ACTIVITY " +
                "--es host 127.0.0.1 --ei port $port --es fingerprint 00",
        )
        assertTrue(out, "Status: ok" in out)
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command),
        ).use { it.readBytes().decodeToString() }

    private fun reports(marking: String = "result = ") =
        shell("logcat -d -s LatencyCheck").lines().count { marking in it }

    // The timeout only catches a hang.
    private fun awaitReports(count: Int, marking: String = "result = ") {
        val deadline = TimeSource.Monotonic.markNow() + 60.seconds
        while (reports(marking) < count) {
            check(!deadline.hasPassedNow()) { "no report" }
            Thread.sleep(100)
        }
    }

    private companion object {
        val ACTIVITY: String = LatencyCheckActivity::class.java.name

        /** In the reason of a check whose connect found nothing listening. */
        const val REFUSED = "ECONNREFUSED"
    }
}
