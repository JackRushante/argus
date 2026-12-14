package dev.argus.ui.model

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Launch
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Mappa gli `iconKey`/`triggerIconKey` (stringhe nei contratti §6) sugli `ImageVector`
 * di `Icons.Rounded.*`, seguendo la mappa icone di docs/design/README.md §9.
 * Chiavi note assenti → si sceglie l'icona piu' vicina; fallback generico Icons.Rounded.Bolt.
 */
fun iconFor(key: String): ImageVector = when (key) {
    "notification" -> Icons.Rounded.Notifications
    "time" -> Icons.Rounded.Schedule
    "geofence" -> Icons.Rounded.MyLocation
    "phone" -> Icons.Rounded.Call
    "connectivity" -> Icons.Rounded.Wifi
    "wifi_off" -> Icons.Rounded.WifiOff
    "mobile_data" -> Icons.Rounded.NetworkCell
    "bluetooth" -> Icons.Rounded.Bluetooth
    "dnd" -> Icons.Rounded.DoNotDisturbOn
    "shell" -> Icons.Rounded.Terminal
    "generative" -> Icons.Rounded.SmartToy
    "notify" -> Icons.Rounded.NotificationsActive
    "cloud" -> Icons.Rounded.CloudUpload
    // Azioni con icona dedicata: evitano che azioni rischiose condividano il
    // fallback generico Bolt con quelle benigne (carry-over review Unit B, design §9).
    "ringer" -> Icons.AutoMirrored.Rounded.VolumeUp
    "launch_app" -> Icons.AutoMirrored.Rounded.Launch
    "open_url" -> Icons.Rounded.Link
    "tap" -> Icons.Rounded.TouchApp
    "input_text" -> Icons.Rounded.Keyboard
    "whatsapp_reply" -> Icons.AutoMirrored.Rounded.Reply
    "control_flow" -> Icons.Rounded.AccountTree // P4: if/while/wait — nodi di flusso
    // Trigger del telefono senza Shizuku (0.4.1).
    "screen" -> Icons.Rounded.Smartphone
    "battery" -> Icons.Rounded.BatteryStd
    "audio_output" -> Icons.Rounded.Headphones
    "mode_changed" -> Icons.Rounded.Tune
    "media" -> Icons.Rounded.MusicNote
    // Avvio manuale (0.4.1): la regola parte solo quando la lancia l'utente.
    "manual" -> Icons.Rounded.PlayCircle
    // App aperta/chiusa (0.5.1).
    "app_event" -> Icons.Rounded.Apps
    // Azioni privilegiate tipizzate (0.5.1).
    "app_control" -> Icons.Rounded.AppBlocking
    "app_permission" -> Icons.Rounded.Security
    "airplane" -> Icons.Rounded.AirplanemodeActive
    "location_services" -> Icons.Rounded.LocationSearching
    "nfc" -> Icons.Rounded.Nfc
    "battery_saver" -> Icons.Rounded.BatterySaver
    "lock_screen" -> Icons.Rounded.ScreenLockPortrait
    "screenshot" -> Icons.Rounded.Screenshot
    // Vocabolario 0.8 (trigger e azioni ancora spenti, ma già resi in approvazione).
    "calendar" -> Icons.Rounded.Event
    "alarm" -> Icons.Rounded.Alarm
    "app_usage" -> Icons.Rounded.Timer
    "user_mode" -> Icons.Rounded.Person
    "intent" -> Icons.Rounded.Download
    "ask" -> Icons.Rounded.QuestionAnswer
    "stored" -> Icons.Rounded.Save
    "reply" -> Icons.AutoMirrored.Rounded.Reply
    "sms" -> Icons.Rounded.Sms
    "send_intent" -> Icons.Rounded.Share
    "screen_call" -> Icons.Rounded.CallEnd
    else -> Icons.Rounded.Bolt
}
