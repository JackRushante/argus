package dev.argus.automation.telephony

import dev.argus.automation.connectivity.ConnectivitySentinelBackend
import dev.argus.automation.foreground.ReceiverWorkLauncher
import dev.argus.automation.foreground.SharedForegroundSentinel
import dev.argus.engine.model.ScreenCallOp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** AM-4 (0.8.2): le altre azioni di una regola che rifiuta la chiamata girano per intero. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenedCallWorkTest {
    private var serviceStarts = 0
    private var serviceStops = 0
    private val backend = object : ConnectivitySentinelBackend {
        override suspend fun start(): Boolean = true.also { serviceStarts++ }
        override suspend fun stop(): Boolean = true.also { serviceStops++ }
    }

    @Test
    fun `a rejected call runs the whole program in the foreground runtime`() = runTest {
        val launcher = ReceiverWorkLauncher(this, SharedForegroundSentinel(backend))
        val steps = mutableListOf<String>()
        val answers = mutableListOf<ScreenCallOp?>()
        ScreenedCallWork(
            scope = this,
            decide = { _, respond -> ScreenCallOp.REJECT.also { respond(it) } },
            launchWork = { launcher.launch("call_screening", it) },
            deliverRejected = { number, at ->
                steps += "$number@$at"
                delay(60_000)
                steps += "sms"
            },
        ).start("021234567", 5L) { answers += it; true }
        runCurrent()

        assertEquals(listOf<ScreenCallOp?>(ScreenCallOp.REJECT), answers)
        assertEquals(1, serviceStarts)
        assertEquals(0, serviceStops)
        advanceUntilIdle()
        assertEquals(listOf("021234567@5", "sms"), steps)
        assertEquals(1, serviceStops)
    }

    @Test
    fun `a call left ringing or a failed decision delivers nothing`() = runTest {
        val answers = mutableListOf<ScreenCallOp?>()
        fun work(decide: suspend (String?, (ScreenCallOp?) -> Boolean) -> ScreenCallOp?) = ScreenedCallWork(
            scope = this,
            decide = decide,
            launchWork = { error("nessun lavoro") },
            deliverRejected = { _, _ -> error("nessuna consegna") },
        ).start(null, 5L) { answers += it; true }
        work { _, respond -> null.also { respond(null) } }
        work { _, respond -> ScreenCallOp.SILENCE.also { respond(it) } }
        work { _, _ -> error("database") }
        advanceUntilIdle()
        assertEquals(listOf(null, ScreenCallOp.SILENCE, null), answers)
    }

    /** Android distrugge il servizio appena risposto: niente del lavoro può vivere nel suo scope. */
    @Test
    fun `the service keeps no scope of its own`() {
        val source = File("src/main/kotlin/dev/argus/automation/telephony/ArgusCallScreeningService.kt").readText()
        assertFalse("SupervisorJob" in source || "onDestroy" in source)
    }
}
