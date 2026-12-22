package dev.argus.automation.base

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.AlarmClock
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.argus.device.RingerMode
import dev.argus.engine.model.DndMode
import dev.argus.engine.model.SettingsScreen
import dev.argus.engine.model.VolumeStream

/**
 * Adapter Android reale della [BaseActionSurface]: esegue le azioni BASE con API di sistema, senza
 * Shizuku (decision record §7.3). Volutamente sottile — nessuna logica di mapping/validazione, che
 * vive in [AndroidBaseActionExecutor] ed è host-testata. Verificato sul device.
 */
class AndroidBaseActionSurface(
    context: Context,
    /**
     * Il processo è in primo piano? Senza Shizuku (`am start`) un'attività parte solo da un processo
     * visibile: da background `startActivity` può «riuscire» senza aprire nulla (BAL), un falso
     * riuscito. Iniettabile per i test; il default legge `ProcessLifecycleOwner` (almeno STARTED).
     */
    private val isProcessForeground: () -> Boolean = { isProcessInForeground() },
) : BaseActionSurface {
    private val appContext = context.applicationContext
    private val notificationManager: NotificationManager
        get() = appContext.getSystemService(NotificationManager::class.java)
    private val audioManager: AudioManager
        get() = appContext.getSystemService(AudioManager::class.java)

    override fun isDndPolicyGranted(): Boolean =
        notificationManager.isNotificationPolicyAccessGranted

    override fun setInterruptionFilter(mode: DndMode) {
        notificationManager.setInterruptionFilter(
            when (mode) {
                DndMode.OFF -> NotificationManager.INTERRUPTION_FILTER_ALL
                DndMode.PRIORITY -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
                DndMode.TOTAL -> NotificationManager.INTERRUPTION_FILTER_NONE
            },
        )
    }

    override fun currentDndMode(): DndMode? =
        dndModeOf(notificationManager.currentInterruptionFilter)

    override fun setRingerMode(mode: RingerMode) {
        audioManager.ringerMode = when (mode) {
            RingerMode.NORMAL -> AudioManager.RINGER_MODE_NORMAL
            RingerMode.VIBRATE -> AudioManager.RINGER_MODE_VIBRATE
            RingerMode.SILENT -> AudioManager.RINGER_MODE_SILENT
        }
    }

    override fun launchPackage(pkg: String): Boolean {
        requireForeground()
        // Non interrogare PackageManager: da Android 11 la package visibility può restituire un
        // falso negativo anche se startActivity è autorizzato. Il selector resta vincolato al
        // package validato dall'executor e Android risolve direttamente la sua launcher activity.
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(pkg)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return startIfAvailable(intent)
    }

    override fun openHttpUrl(url: String) {
        requireForeground()
        startActivityGuarded(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    override fun setAlarm(hour: Int, minute: Int, label: String?, skipUi: Boolean): Boolean {
        requireForeground()
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        return startIfAvailable(intent)
    }

    override fun setTimer(seconds: Int, label: String?, skipUi: Boolean): Boolean {
        requireForeground()
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        return startIfAvailable(intent)
    }

    override fun maxStreamVolume(stream: VolumeStream): Int =
        audioManager.getStreamMaxVolume(streamType(stream))

    override fun setStreamVolume(stream: VolumeStream, level: Int) {
        audioManager.setStreamVolume(streamType(stream), level, 0)
    }

    override fun currentStreamVolume(stream: VolumeStream): Int? =
        audioManager.getStreamVolume(streamType(stream))

    override fun minStreamVolume(stream: VolumeStream): Int =
        audioManager.getStreamMinVolume(streamType(stream))

    override fun currentRingerMode(): RingerMode? = when (audioManager.ringerMode) {
        AudioManager.RINGER_MODE_NORMAL -> RingerMode.NORMAL
        AudioManager.RINGER_MODE_VIBRATE -> RingerMode.VIBRATE
        AudioManager.RINGER_MODE_SILENT -> RingerMode.SILENT
        else -> null
    }

    override fun setTorchMode(on: Boolean): Boolean {
        val cameraManager = appContext.getSystemService(CameraManager::class.java) ?: return false
        return try {
            val flashCameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cameraManager.setTorchMode(flashCameraId, on)
            true
        } catch (_: CameraAccessException) {
            false
        }
    }

    override fun openSettingsScreen(screen: SettingsScreen, pkg: String?): Boolean {
        requireForeground()
        val intent = settingsIntent(screen, pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return startIfAvailable(intent)
    }

    override fun vibrateOneShot(durationMs: Int): Boolean {
        val vibrator = vibrator() ?: return false
        if (!vibrator.hasVibrator()) return false
        vibrator.vibrate(
            VibrationEffect.createOneShot(durationMs.toLong(), VibrationEffect.DEFAULT_AMPLITUDE),
        )
        return true
    }

    private fun streamType(stream: VolumeStream): Int = when (stream) {
        VolumeStream.MEDIA -> AudioManager.STREAM_MUSIC
        VolumeStream.RING -> AudioManager.STREAM_RING
        VolumeStream.ALARM -> AudioManager.STREAM_ALARM
        VolumeStream.NOTIFICATION -> AudioManager.STREAM_NOTIFICATION
    }

    private fun vibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Vibrator::class.java)
        }

    /** Da background non si chiama `startActivity`: lo dichiariamo bloccato (`activity_start_blocked`). */
    private fun requireForeground() {
        if (!isProcessForeground()) throw ActivityStartBlockedException()
    }

    /** Prova direttamente l'Intent senza query preventive soggette a package visibility. */
    private fun startIfAvailable(intent: Intent): Boolean {
        return try {
            appContext.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (error: Exception) {
            throw ActivityStartBlockedException(error)
        }
    }

    /** `startActivity` da background è bloccato da Android 14+/OEM (caveat BAL): traduciamo il fallimento
     *  in [ActivityStartBlockedException] così l'executor emette `activity_start_blocked` (onesto), non
     *  il generico `action_failed`. Il percorso affidabile da automazione è il privilegiato `am start`. */
    private fun startActivityGuarded(intent: Intent) {
        try {
            appContext.startActivity(intent)
        } catch (error: Exception) {
            throw ActivityStartBlockedException(error)
        }
    }
}

/** Enum CHIUSO → Intent Settings.ACTION_* fisso: nessuna action-string arbitraria (no routing-sink). */
internal fun settingsIntent(screen: SettingsScreen, pkg: String?): Intent = when (screen) {
    SettingsScreen.WIFI -> Intent(Settings.ACTION_WIFI_SETTINGS)
    SettingsScreen.BLUETOOTH -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
    SettingsScreen.DISPLAY -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
    SettingsScreen.SOUND -> Intent(Settings.ACTION_SOUND_SETTINGS)
    SettingsScreen.LOCATION -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
    SettingsScreen.BATTERY -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
    SettingsScreen.DATE -> Intent(Settings.ACTION_DATE_SETTINGS)
    SettingsScreen.APP_DETAILS -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        .setData(Uri.fromParts("package", pkg.orEmpty(), null))
    SettingsScreen.SETTINGS -> Intent(Settings.ACTION_SETTINGS)
}

/** Filtro di interruzione di Android → modalita' Non disturbare; solo-sveglie e sconosciuto = `null`. */
internal fun dndModeOf(filter: Int): DndMode? = when (filter) {
    NotificationManager.INTERRUPTION_FILTER_ALL -> DndMode.OFF
    NotificationManager.INTERRUPTION_FILTER_PRIORITY -> DndMode.PRIORITY
    NotificationManager.INTERRUPTION_FILTER_NONE -> DndMode.TOTAL
    else -> null
}

/**
 * Primo piano = `ProcessLifecycleOwner` almeno STARTED. Se il lifecycle non è leggibile si considera in
 * background (0.7.2): l'apertura passa alla notifica «Tocca per aprire» invece di un avvio che Android
 * può bloccare in silenzio e che il Log registrerebbe come riuscito.
 */
internal fun isProcessInForeground(
    state: () -> Lifecycle.State = { ProcessLifecycleOwner.get().lifecycle.currentState },
): Boolean = runCatching { state().isAtLeast(Lifecycle.State.STARTED) }.getOrDefault(false)
