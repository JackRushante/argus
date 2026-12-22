package dev.argus.automation.base

import android.app.NotificationManager
import dev.argus.device.RingerMode
import dev.argus.engine.model.DndMode
import dev.argus.engine.model.SettingsScreen
import dev.argus.engine.model.VolumeStream
import dev.argus.engine.runtime.ActionResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Esecuzione delle azioni BASE con API Android normali (nessuno Shizuku): mapping, grant e
 * validazione sono JVM-puri, la superficie Android è un seam iniettabile (piano P3-3 §1).
 */
class AndroidBaseActionExecutorTest {

    private data class AlarmCall(val hour: Int, val minute: Int, val label: String?, val skipUi: Boolean)
    private data class TimerCall(val seconds: Int, val label: String?, val skipUi: Boolean)
    private data class VolumeCall(val stream: VolumeStream, val level: Int)
    private data class SettingsCall(val screen: SettingsScreen, val pkg: String?)

    private class FakeSurface(
        var dndGranted: Boolean = true,
        var launchable: Boolean = true,
        var alarmResolvable: Boolean = true,
        var settingsResolvable: Boolean = true,
        var torchAvailable: Boolean = true,
        var vibratorAvailable: Boolean = true,
        var streamMax: Int = 15,
        var throwOn: String? = null,
        var blockedOn: String? = null,
        /** Falso: l'API normale non cambia il filtro (Android 15+: tocca solo la modalita' creata da Argus). */
        var dndAppliesChange: Boolean = true,
        /** Quante letture dello stato passano prima che il cambio sia visibile (latenza di NMS). */
        var dndReadsBeforeVisible: Int = 0,
        var currentDnd: DndMode? = DndMode.OFF,
    ) : BaseActionSurface {
        private var pendingDnd: DndMode? = null
        private var remainingReads = 0
        val dndModes = mutableListOf<DndMode>()
        val ringerModes = mutableListOf<RingerMode>()
        val launched = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val alarms = mutableListOf<AlarmCall>()
        val timers = mutableListOf<TimerCall>()
        val volumes = mutableListOf<VolumeCall>()
        val torch = mutableListOf<Boolean>()
        val settingsScreens = mutableListOf<SettingsCall>()
        val vibrations = mutableListOf<Int>()

        /** Ciò che il telefono risponde rileggendo: null = non leggibile. */
        var volumeReadback: Int? = null
        var ringerReadback: RingerMode? = null
        var streamMin = 0

        override fun currentStreamVolume(stream: VolumeStream): Int? = volumeReadback
        override fun minStreamVolume(stream: VolumeStream): Int = streamMin
        override fun currentRingerMode(): RingerMode? = ringerReadback
        override fun isDndPolicyGranted(): Boolean = dndGranted
        override fun setInterruptionFilter(mode: DndMode) {
            if (throwOn == "dnd") error("boom")
            dndModes += mode
            if (dndAppliesChange) {
                pendingDnd = mode
                remainingReads = dndReadsBeforeVisible
            }
        }
        override fun currentDndMode(): DndMode? {
            pendingDnd?.let { pending ->
                if (remainingReads <= 0) {
                    currentDnd = pending
                    pendingDnd = null
                } else {
                    remainingReads -= 1
                }
            }
            return currentDnd
        }
        override fun setRingerMode(mode: RingerMode) {
            if (throwOn == "ringer") error("boom")
            ringerModes += mode
        }
        override fun launchPackage(pkg: String): Boolean {
            if (throwOn == "launch") error("boom")
            if (blockedOn == "launch") throw ActivityStartBlockedException()
            if (!launchable) return false
            launched += pkg
            return true
        }
        override fun openHttpUrl(url: String) {
            if (throwOn == "open") error("boom")
            opened += url
        }
        override fun setAlarm(hour: Int, minute: Int, label: String?, skipUi: Boolean): Boolean {
            if (throwOn == "alarm") error("boom")
            if (blockedOn == "alarm") throw ActivityStartBlockedException()
            if (!alarmResolvable) return false
            alarms += AlarmCall(hour, minute, label, skipUi)
            return true
        }
        override fun setTimer(seconds: Int, label: String?, skipUi: Boolean): Boolean {
            if (throwOn == "timer") error("boom")
            if (!alarmResolvable) return false
            timers += TimerCall(seconds, label, skipUi)
            return true
        }
        override fun maxStreamVolume(stream: VolumeStream): Int = streamMax
        override fun setStreamVolume(stream: VolumeStream, level: Int) {
            if (throwOn == "volume") error("boom")
            volumes += VolumeCall(stream, level)
        }
        override fun setTorchMode(on: Boolean): Boolean {
            if (throwOn == "torch") error("boom")
            if (!torchAvailable) return false
            torch += on
            return true
        }
        override fun openSettingsScreen(screen: SettingsScreen, pkg: String?): Boolean {
            if (throwOn == "settings") error("boom")
            if (!settingsResolvable) return false
            settingsScreens += SettingsCall(screen, pkg)
            return true
        }
        override fun vibrateOneShot(durationMs: Int): Boolean {
            if (throwOn == "vibrate") error("boom")
            if (!vibratorAvailable) return false
            vibrations += durationMs
            return true
        }
    }

    @Test
    fun `a volume or ringer change the phone ignores is a failure`() = runTest {
        val surface = FakeSurface(dndGranted = true)
        val executor = AndroidBaseActionExecutor(surface)
        surface.volumeReadback = 0
        surface.ringerReadback = RingerMode.NORMAL

        assertEquals(ActionResult.Failure("volume_change_not_applied"), executor.setVolume(VolumeStream.MEDIA, 100))
        assertEquals(ActionResult.Failure("ringer_change_not_applied"), executor.setRinger(RingerMode.VIBRATE))
        assertEquals(ActionResult.Success, executor.setRinger(RingerMode.NORMAL))
        // Il minimo dello stream (la sveglia non scende a zero) non è un rifiuto.
        surface.streamMin = 1
        surface.volumeReadback = 1
        assertEquals(ActionResult.Success, executor.setVolume(VolumeStream.ALARM, 0))
    }

    @Test
    fun `set dnd applies the mode when policy is granted`() = runTest {
        val surface = FakeSurface(dndGranted = true)
        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.PRIORITY)
        assertEquals(ActionResult.Success, result)
        assertEquals(listOf(DndMode.PRIORITY), surface.dndModes)
    }

    @Test
    fun `set dnd fails clean without policy grant and never touches the filter`() = runTest {
        val surface = FakeSurface(dndGranted = false)
        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.TOTAL)
        assertEquals(ActionResult.Failure("dnd_policy_unavailable"), result)
        assertTrue(surface.dndModes.isEmpty())
    }

    @Test
    fun `set dnd never reports success when the system did not apply the change`() = runTest {
        // Android 15+: spegnere il Non disturbare da app tocca solo la modalita' creata dall'app,
        // non quella attivata a mano. La chiamata ritorna senza errori ma lo stato non cambia.
        val surface = FakeSurface(dndAppliesChange = false, currentDnd = DndMode.TOTAL)

        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.OFF)

        assertEquals(ActionResult.Failure("dnd_change_not_applied"), result)
        assertEquals(listOf(DndMode.OFF), surface.dndModes)
    }

    @Test
    fun `set dnd waits a moment for the change to become visible`() = runTest {
        val surface = FakeSurface(dndReadsBeforeVisible = 1)

        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.PRIORITY)

        assertEquals(ActionResult.Success, result)
    }

    @Test
    fun `set dnd retries through the privileged command when the change was not applied`() = runTest {
        val surface = FakeSurface(dndAppliesChange = false, currentDnd = DndMode.TOTAL)
        var retries = 0

        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.OFF) {
            retries += 1
            surface.currentDnd = DndMode.OFF // il comando di sistema ha funzionato
            ActionResult.Success
        }

        assertEquals(ActionResult.Success, result)
        assertEquals(1, retries)
    }

    @Test
    fun `set dnd is a failure when even the privileged command leaves the state unchanged`() = runTest {
        val surface = FakeSurface(dndAppliesChange = false, currentDnd = DndMode.TOTAL)
        var retries = 0

        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.OFF) {
            retries += 1
            ActionResult.Success
        }

        assertEquals(ActionResult.Failure("dnd_change_not_applied"), result)
        assertEquals(1, retries)
    }

    @Test
    fun `set dnd keeps the typed failure of the privileged retry`() = runTest {
        val surface = FakeSurface(dndAppliesChange = false, currentDnd = DndMode.TOTAL)

        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.OFF) {
            ActionResult.Failure("shizuku_timeout")
        }

        assertEquals(ActionResult.Failure("shizuku_timeout"), result)
    }

    @Test
    fun `set dnd does not retry when the first call already worked`() = runTest {
        val surface = FakeSurface(currentDnd = DndMode.OFF)
        var retries = 0

        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.TOTAL) {
            retries += 1
            ActionResult.Success
        }

        assertEquals(ActionResult.Success, result)
        assertEquals(0, retries)
    }

    @Test
    fun `set dnd fails closed when the current state cannot be read`() = runTest {
        val surface = FakeSurface(currentDnd = null, dndAppliesChange = false)

        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.OFF)

        assertEquals(ActionResult.Failure("dnd_change_not_applied"), result)
    }

    @Test
    fun `interruption filters map to the dnd modes and the others are unknown`() {
        assertEquals(DndMode.OFF, dndModeOf(NotificationManager.INTERRUPTION_FILTER_ALL))
        assertEquals(DndMode.PRIORITY, dndModeOf(NotificationManager.INTERRUPTION_FILTER_PRIORITY))
        assertEquals(DndMode.TOTAL, dndModeOf(NotificationManager.INTERRUPTION_FILTER_NONE))
        assertEquals(null, dndModeOf(NotificationManager.INTERRUPTION_FILTER_ALARMS))
        assertEquals(null, dndModeOf(NotificationManager.INTERRUPTION_FILTER_UNKNOWN))
    }

    @Test
    fun `ringer normal needs no policy`() = runTest {
        val surface = FakeSurface(dndGranted = false)
        val result = AndroidBaseActionExecutor(surface).setRinger(RingerMode.NORMAL)
        assertEquals(ActionResult.Success, result)
        assertEquals(listOf(RingerMode.NORMAL), surface.ringerModes)
    }

    @Test
    fun `ringer silencing modes require policy grant`() = runTest {
        val denied = FakeSurface(dndGranted = false)
        assertEquals(
            ActionResult.Failure("ringer_policy_unavailable"),
            AndroidBaseActionExecutor(denied).setRinger(RingerMode.SILENT),
        )
        assertTrue(denied.ringerModes.isEmpty())

        val granted = FakeSurface(dndGranted = true)
        assertEquals(
            ActionResult.Success,
            AndroidBaseActionExecutor(granted).setRinger(RingerMode.SILENT),
        )
        assertEquals(listOf(RingerMode.SILENT), granted.ringerModes)
    }

    @Test
    fun `launch app succeeds for a launchable package`() = runTest {
        val surface = FakeSurface(launchable = true)
        val result = AndroidBaseActionExecutor(surface).launchApp("com.example.app")
        assertEquals(ActionResult.Success, result)
        assertEquals(listOf("com.example.app"), surface.launched)
    }

    @Test
    fun `launch app fails clean when the package has no launcher entry`() = runTest {
        val surface = FakeSurface(launchable = false)
        val result = AndroidBaseActionExecutor(surface).launchApp("com.example.app")
        assertEquals(ActionResult.Failure("launch_app_unresolved"), result)
    }

    @Test
    fun `launch app rejects a malformed package before touching Android`() = runTest {
        val surface = FakeSurface()
        val result = AndroidBaseActionExecutor(surface).launchApp("not a package")
        assertEquals(ActionResult.Failure("action_invalid"), result)
        assertTrue(surface.launched.isEmpty())
    }

    @Test
    fun `open url accepts http and https and rejects the rest`() = runTest {
        val surface = FakeSurface()
        val executor = AndroidBaseActionExecutor(surface)
        assertEquals(ActionResult.Success, executor.openUrl("https://example.org/a"))
        assertEquals(ActionResult.Failure("open_url_invalid"), executor.openUrl("javascript:alert(1)"))
        assertEquals(ActionResult.Failure("open_url_invalid"), executor.openUrl("ftp://example.org"))
        assertEquals(listOf("https://example.org/a"), surface.opened)
    }

    @Test
    fun `set alarm forwards the extras to the surface for a valid time`() = runTest {
        val surface = FakeSurface()
        val result = AndroidBaseActionExecutor(surface).setAlarm(7, 30, "Palestra", skipUi = true)
        assertEquals(ActionResult.Success, result)
        assertEquals(listOf(AlarmCall(7, 30, "Palestra", true)), surface.alarms)
    }

    @Test
    fun `set alarm rejects an out-of-range time before touching Android`() = runTest {
        val surface = FakeSurface()
        val executor = AndroidBaseActionExecutor(surface)
        assertEquals(ActionResult.Failure("action_invalid"), executor.setAlarm(24, 0, null, skipUi = true))
        assertEquals(ActionResult.Failure("action_invalid"), executor.setAlarm(-1, 0, null, skipUi = true))
        assertEquals(ActionResult.Failure("action_invalid"), executor.setAlarm(7, 60, null, skipUi = true))
        assertEquals(ActionResult.Failure("action_invalid"), executor.setAlarm(7, -1, null, skipUi = true))
        assertTrue(surface.alarms.isEmpty())
    }

    @Test
    fun `set alarm fails clean when no clock app resolves the intent`() = runTest {
        val surface = FakeSurface(alarmResolvable = false)
        val result = AndroidBaseActionExecutor(surface).setAlarm(8, 0, null, skipUi = true)
        assertEquals(ActionResult.Failure("alarm_app_unresolved"), result)
    }

    @Test
    fun `set timer forwards the length to the surface for a valid duration`() = runTest {
        val surface = FakeSurface()
        val result = AndroidBaseActionExecutor(surface).setTimer(300, "Pasta", skipUi = true)
        assertEquals(ActionResult.Success, result)
        assertEquals(listOf(TimerCall(300, "Pasta", true)), surface.timers)
    }

    @Test
    fun `set timer rejects a non-positive or over-day duration`() = runTest {
        val surface = FakeSurface()
        val executor = AndroidBaseActionExecutor(surface)
        assertEquals(ActionResult.Failure("action_invalid"), executor.setTimer(0, null, skipUi = true))
        assertEquals(ActionResult.Failure("action_invalid"), executor.setTimer(-5, null, skipUi = true))
        assertEquals(ActionResult.Failure("action_invalid"), executor.setTimer(86_401, null, skipUi = true))
        assertTrue(surface.timers.isEmpty())
    }

    @Test
    fun `set timer accepts the inclusive one-day boundary`() = runTest {
        val surface = FakeSurface()
        assertEquals(ActionResult.Success, AndroidBaseActionExecutor(surface).setTimer(86_400, null, skipUi = true))
        assertEquals(listOf(TimerCall(86_400, null, true)), surface.timers)
    }

    @Test
    fun `set timer fails clean when no clock app resolves the intent`() = runTest {
        val surface = FakeSurface(alarmResolvable = false)
        val result = AndroidBaseActionExecutor(surface).setTimer(60, null, skipUi = true)
        assertEquals(ActionResult.Failure("alarm_app_unresolved"), result)
    }

    @Test
    fun `set alarm surface exceptions become typed failures`() = runTest {
        val surface = FakeSurface(throwOn = "alarm")
        val result = AndroidBaseActionExecutor(surface).setAlarm(7, 0, null, skipUi = true)
        assertEquals(ActionResult.Failure("action_failed"), result)
    }

    @Test
    fun `a blocked background activity start is a distinct honest failure`() = runTest {
        // Caveat BAL: da background startActivity viene bloccato → codice onesto, non action_failed.
        assertEquals(
            ActionResult.Failure("activity_start_blocked"),
            AndroidBaseActionExecutor(FakeSurface(blockedOn = "alarm")).setAlarm(7, 0, null, skipUi = true),
        )
        assertEquals(
            ActionResult.Failure("activity_start_blocked"),
            AndroidBaseActionExecutor(FakeSurface(blockedOn = "launch")).launchApp("com.example.app"),
        )
    }

    @Test
    fun `set volume maps a percentage onto the stream maximum`() = runTest {
        // level è una PERCENTUALE: 50% di un max reale 16 = 8 (non l'indice assoluto 50/50).
        val surface = FakeSurface(streamMax = 16)
        val result = AndroidBaseActionExecutor(surface).setVolume(VolumeStream.MEDIA, 50)
        assertEquals(ActionResult.Success, result)
        assertEquals(listOf(VolumeCall(VolumeStream.MEDIA, 8)), surface.volumes)
    }

    @Test
    fun `set volume at 100 percent reaches the stream maximum`() = runTest {
        val surface = FakeSurface(streamMax = 16)
        assertEquals(ActionResult.Success, AndroidBaseActionExecutor(surface).setVolume(VolumeStream.ALARM, 100))
        assertEquals(listOf(VolumeCall(VolumeStream.ALARM, 16)), surface.volumes)
    }

    @Test
    fun `set volume never silences a positive percentage`() = runTest {
        // 1% di 16 arrotonda a 0, ma una percentuale > 0 non deve mai silenziare: minimo 1.
        val surface = FakeSurface(streamMax = 16)
        assertEquals(ActionResult.Success, AndroidBaseActionExecutor(surface).setVolume(VolumeStream.ALARM, 1))
        assertEquals(listOf(VolumeCall(VolumeStream.ALARM, 1)), surface.volumes)
    }

    @Test
    fun `set volume at 0 percent is a real zero`() = runTest {
        val surface = FakeSurface(streamMax = 16)
        assertEquals(ActionResult.Success, AndroidBaseActionExecutor(surface).setVolume(VolumeStream.MEDIA, 0))
        assertEquals(listOf(VolumeCall(VolumeStream.MEDIA, 0)), surface.volumes)
    }

    @Test
    fun `set volume rejects a percentage outside 0 to 100 before touching Android`() = runTest {
        val surface = FakeSurface()
        val executor = AndroidBaseActionExecutor(surface)
        assertEquals(ActionResult.Failure("action_invalid"), executor.setVolume(VolumeStream.MEDIA, -1))
        assertEquals(ActionResult.Failure("action_invalid"), executor.setVolume(VolumeStream.MEDIA, 101))
        assertTrue(surface.volumes.isEmpty())
    }

    @Test
    fun `silencing ring or notification requires the dnd policy grant`() = runTest {
        val surface = FakeSurface(dndGranted = false)
        val executor = AndroidBaseActionExecutor(surface)
        assertEquals(ActionResult.Failure("volume_policy_unavailable"), executor.setVolume(VolumeStream.RING, 0))
        assertEquals(ActionResult.Failure("volume_policy_unavailable"), executor.setVolume(VolumeStream.NOTIFICATION, 0))
        assertTrue(surface.volumes.isEmpty())
        // Media a 0 non silenzia la suoneria: nessun grant richiesto.
        assertEquals(ActionResult.Success, executor.setVolume(VolumeStream.MEDIA, 0))
        assertEquals(listOf(VolumeCall(VolumeStream.MEDIA, 0)), surface.volumes)
    }

    @Test
    fun `set flashlight toggles the torch and reports torch_unavailable when no flash`() = runTest {
        val on = FakeSurface()
        assertEquals(ActionResult.Success, AndroidBaseActionExecutor(on).setFlashlight(true))
        assertEquals(listOf(true), on.torch)

        val none = FakeSurface(torchAvailable = false)
        assertEquals(ActionResult.Failure("torch_unavailable"), AndroidBaseActionExecutor(none).setFlashlight(true))
    }

    @Test
    fun `open settings screen forwards a resolvable screen`() = runTest {
        val surface = FakeSurface()
        assertEquals(ActionResult.Success, AndroidBaseActionExecutor(surface).openSettingsScreen(SettingsScreen.WIFI, null))
        assertEquals(listOf(SettingsCall(SettingsScreen.WIFI, null)), surface.settingsScreens)
    }

    @Test
    fun `open settings screen requires a valid package only for app details`() = runTest {
        val surface = FakeSurface()
        val executor = AndroidBaseActionExecutor(surface)
        assertEquals(ActionResult.Failure("action_invalid"), executor.openSettingsScreen(SettingsScreen.APP_DETAILS, null))
        assertEquals(ActionResult.Failure("action_invalid"), executor.openSettingsScreen(SettingsScreen.APP_DETAILS, "not a pkg"))
        assertTrue(surface.settingsScreens.isEmpty())
        assertEquals(ActionResult.Success, executor.openSettingsScreen(SettingsScreen.APP_DETAILS, "com.example.app"))
        assertEquals(listOf(SettingsCall(SettingsScreen.APP_DETAILS, "com.example.app")), surface.settingsScreens)
    }

    @Test
    fun `open settings screen fails clean when the intent does not resolve`() = runTest {
        val surface = FakeSurface(settingsResolvable = false)
        assertEquals(
            ActionResult.Failure("settings_screen_unresolved"),
            AndroidBaseActionExecutor(surface).openSettingsScreen(SettingsScreen.BLUETOOTH, null),
        )
    }

    @Test
    fun `vibrate forwards a valid duration and rejects an out of range one`() = runTest {
        val surface = FakeSurface()
        val executor = AndroidBaseActionExecutor(surface)
        assertEquals(ActionResult.Success, executor.vibrate(250))
        assertEquals(ActionResult.Success, executor.vibrate(10_000))
        assertEquals(listOf(250, 10_000), surface.vibrations)
        assertEquals(ActionResult.Failure("action_invalid"), executor.vibrate(0))
        assertEquals(ActionResult.Failure("action_invalid"), executor.vibrate(10_001))
    }

    @Test
    fun `vibrate reports vibrator_unavailable when the device has no vibrator`() = runTest {
        val surface = FakeSurface(vibratorAvailable = false)
        assertEquals(ActionResult.Failure("vibrator_unavailable"), AndroidBaseActionExecutor(surface).vibrate(100))
    }

    @Test
    fun `manager pack surface exceptions become typed failures`() = runTest {
        assertEquals(ActionResult.Failure("action_failed"), AndroidBaseActionExecutor(FakeSurface(throwOn = "volume")).setVolume(VolumeStream.MEDIA, 5))
        assertEquals(ActionResult.Failure("action_failed"), AndroidBaseActionExecutor(FakeSurface(throwOn = "torch")).setFlashlight(true))
        assertEquals(ActionResult.Failure("action_failed"), AndroidBaseActionExecutor(FakeSurface(throwOn = "settings")).openSettingsScreen(SettingsScreen.WIFI, null))
        assertEquals(ActionResult.Failure("action_failed"), AndroidBaseActionExecutor(FakeSurface(throwOn = "vibrate")).vibrate(100))
    }

    @Test
    fun `surface exceptions become typed failures`() = runTest {
        val surface = FakeSurface(dndGranted = true, throwOn = "dnd")
        val result = AndroidBaseActionExecutor(surface).setDnd(DndMode.OFF)
        assertEquals(ActionResult.Failure("action_failed"), result)
    }
}
