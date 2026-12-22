@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.argus.engine.model
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

enum class DndMode { OFF, PRIORITY, TOTAL }
enum class ActionTier { DETERMINISTIC, GENERATIVE }
/** Estrattori integrati di `copy_to_clipboard`, senza AI. */
@Serializable
enum class ClipboardExtract { OTP }

/**
 * Modalità tema di [Action.SetDarkMode]. Enum CHIUSO: mappato 1:1 sull'argomento di
 * `cmd uimode night no|yes|auto` (OFF→"no", ON→"yes", AUTO→"auto"). Nessuna stringa arbitraria.
 *
 * Il compilatore LLM usa il wire lowercase documentato (`off|on|auto`), mentre gli snapshot
 * persistiti fino alla v0.3.0 usano l'enum uppercase. Il serializer accetta entrambi ma continua a
 * scrivere uppercase: così correggiamo il confine LLM senza invalidare fingerprint già approvati.
 */
@Serializable(with = NightModeSerializer::class)
enum class NightMode { OFF, ON, AUTO }

object NightModeSerializer : KSerializer<NightMode> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.argus.engine.model.NightMode", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: NightMode) {
        encoder.encodeString(value.name)
    }

    override fun deserialize(decoder: Decoder): NightMode {
        val raw = decoder.decodeString()
        return when (raw) {
            "off", "OFF" -> NightMode.OFF
            "on", "ON" -> NightMode.ON
            "auto", "AUTO" -> NightMode.AUTO
            else -> throw IllegalArgumentException("NightMode non valido: $raw")
        }
    }
}

/**
 * Sink di consegna del testo generato da [Action.InvokeLlm] (#59). Enum CHIUSO e SENZA @SerialName:
 * serializza col nome UPPERCASE, coerente con [ArgusJson] case-sensitive.
 * - [WHATSAPP_REPLY]: il testo è inviato come reply WhatsApp al mittente del trigger (profilo P1).
 * - [LOCAL_NOTIFICATION]: il testo diventa una notifica locale, da un trigger qualsiasi.
 * - [CAPTURE_ONLY]: il testo resta nel programma P4 come variabile [Action.InvokeLlm.captureAs].
 */
@Serializable
enum class GenerativeDeliverMode { WHATSAPP_REPLY, LOCAL_NOTIFICATION, CAPTURE_ONLY }

/** Stream audio target di [Action.SetVolume]. Enum chiuso: mappato 1:1 su AudioManager.STREAM_*. */
enum class VolumeStream { MEDIA, RING, ALARM, NOTIFICATION }

/**
 * Schermata Impostazioni target di [Action.OpenSettingsScreen]. Enum CHIUSO (mai una action-string
 * arbitraria): evita il routing-sink di `startActivity` verso Intent Settings.ACTION_* liberi.
 * `APP_DETAILS` è l'unico che consuma un `pkg`.
 */
enum class SettingsScreen { WIFI, BLUETOOTH, DISPLAY, SOUND, LOCATION, BATTERY, DATE, APP_DETAILS, SETTINGS }

/** Marker chiuso per impedire che la lane accetti azioni deterministiche per errore. */
sealed interface GenerativeAction

/** Discriminatori wire stabili condivisi da JSON, manifest capability e journal. */
object ActionTypeIds {
    const val SET_WIFI = "set_wifi"
    const val SET_BLUETOOTH = "set_bluetooth"
    const val SET_DND = "set_dnd"
    const val SET_RINGER = "set_ringer"
    const val LAUNCH_APP = "launch_app"
    const val OPEN_URL = "open_url"
    const val SHOW_NOTIFICATION = "show_notification"
    const val TAP = "tap"
    const val INPUT_TEXT = "input_text"
    const val WHATSAPP_REPLY = "whatsapp_reply"
    const val RUN_SHELL = "run_shell"
    const val COPY_TO_CLIPBOARD = "copy_to_clipboard"
    const val COPY_TEXT = "copy_text"
    const val SET_MOBILE_DATA = "set_mobile_data"
    const val SET_ALARM = "set_alarm"
    const val SET_TIMER = "set_timer"
    const val SET_VOLUME = "set_volume"
    const val SET_FLASHLIGHT = "set_flashlight"
    const val SET_DARK_MODE = "set_dark_mode"
    const val OPEN_SETTINGS_SCREEN = "open_settings_screen"
    const val VIBRATE = "vibrate"
    const val WRITE_SETTING = "write_setting"
    const val INVOKE_LLM = "invoke_llm"
    const val INVOKE_LLM_V2 = "invoke_llm_v2"
    const val WAIT = "wait"
    // 0.4.1: azioni senza Shizuku (lettura ad alta voce, tasti multimediali, schermo) e chiamata HTTP.
    const val SPEAK = "speak"
    const val MEDIA_CONTROL = "media_control"
    const val SET_BRIGHTNESS = "set_brightness"
    const val SET_ROTATION = "set_rotation"
    const val HTTP_REQUEST = "http_request"
    // 0.5.1: azioni privilegiate tipizzate (Shizuku, Sui o root), vocabolario chiuso al posto di run_shell.
    const val APP_CONTROL = "app_control"
    const val SET_AIRPLANE = "set_airplane"
    const val SET_LOCATION = "set_location"
    const val SET_NFC = "set_nfc"
    const val SET_BATTERY_SAVER = "set_battery_saver"
    const val LOCK_SCREEN = "lock_screen"
    const val SCREENSHOT = "screenshot"
    const val APP_PERMISSION = "app_permission"
    // 0.5.1: computer-use lento via Accessibilità (macro di passi su controlli, senza AI allo scatto).
    const val UI_STEPS = "ui_steps"
    // 0.8 scaffold: azioni nuove, spente finché il loro FeatureGate è off (vedi FeatureGates).
    const val ASK = "ask"
    const val SET_STORED = "set_stored"
    const val SET_USER_MODE = "set_user_mode"
    const val NOTIFICATION_REPLY = "notification_reply"
    const val NOTIFICATION_ACTION = "notification_action"
    const val SEND_SMS = "send_sms"
    const val CALL_NUMBER = "call_number"
    const val SEND_INTENT = "send_intent"
    const val SCREEN_CALL = "screen_call"
    // Control-flow strutturato P4 §2.3: contenitori, non azioni foglia.
    const val IF = "if"
    const val WHILE = "while"
}

/**
 * Profilo P1 dell'azione generativa: l'unico contratto InvokeLlm che la lane esegue davvero.
 * Validator, derivazione capability e lane devono restare allineati a queste costanti.
 */
object GenerativeContract {
    const val CONTEXT_NOTIFICATION = "notification"
    const val CONTEXT_STATE = "state"
    /** Tool wire di reply: coincide con ActionTypeIds.WHATSAPP_REPLY. */
    const val TOOL_WHATSAPP_REPLY = ActionTypeIds.WHATSAPP_REPLY
    /** Tool raw richiesto a runtime quando il contesto include lo stato device. */
    const val TOOL_STATE_READ = "state.read"
    /** Tool web di sola lettura, server-side (wire-name col punto). */
    const val TOOL_WEB_SEARCH = "web.search"
    val CONTEXT_SOURCES: Set<String> = setOf(CONTEXT_NOTIFICATION, CONTEXT_STATE)
    val ALLOWED_TOOLS: List<String> = listOf(TOOL_WHATSAPP_REPLY)
    /** Tool di contesto opzionali di sola lettura ammessi accanto al reply obbligatorio. */
    val OPTIONAL_TOOLS: Set<String> = setOf(TOOL_WEB_SEARCH)

    /** allowedTools valido per un'azione generativa: contiene il reply (sink obbligatorio), nessun
     *  duplicato, e per il resto SOLO tool di contesto opzionali di sola lettura (web). shell/automation.*
     *  restano vietati da DraftValidator. */
    fun isAllowedToolset(tools: List<String>): Boolean =
        TOOL_WHATSAPP_REPLY in tools &&
            tools.size == tools.toSet().size &&
            tools.all { it == TOOL_WHATSAPP_REPLY || it in OPTIONAL_TOOLS }

    /** allowedTools valido per il sink NOTIFICA (#59): nessun duplicato, SOLO [TOOL_WEB_SEARCH]
     *  opzionale, MAI whatsapp_reply (la notifica È il sink, non un tool di uscita). Lista vuota
     *  valida (il testo si genera dal solo goal). */
    fun isNotificationToolset(tools: List<String>): Boolean =
        tools.size == tools.toSet().size && tools.all { it == TOOL_WEB_SEARCH }
}

@Serializable
sealed interface Action {
    val tier: ActionTier
        get() = when (this) {
            is InvokeLlm,
            is InvokeLlmV2,
            -> ActionTier.GENERATIVE
            // Control-flow: generativo se e solo se contiene (a qualsiasi profondità) un'azione
            // generativa. Così il gate cooldown generativo del validator scatta anche su generativi
            // annidati in if/while (fail-closed sul tier aggregato).
            is If -> if (containsGenerative(then + orElse)) {
                ActionTier.GENERATIVE
            } else {
                ActionTier.DETERMINISTIC
            }
            is While -> if (containsGenerative(body)) {
                ActionTier.GENERATIVE
            } else {
                ActionTier.DETERMINISTIC
            }
            is SetWifi,
            is SetBluetooth,
            is SetMobileData,
            is SetDnd,
            is SetRinger,
            is LaunchApp,
            is OpenUrl,
            is ShowNotification,
            is Tap,
            is InputText,
            is WhatsAppReply,
            is RunShell,
            is CopyToClipboard,
            is CopyText,
            is SetAlarm,
            is SetTimer,
            is SetVolume,
            is SetFlashlight,
            is SetDarkMode,
            is OpenSettingsScreen,
            is Vibrate,
            is WriteSetting,
            is Wait,
            is Speak,
            is MediaControl,
            is SetBrightness,
            is SetRotation,
            is HttpRequest,
            is AppControl,
            is SetAirplane,
            is SetLocation,
            is SetNfc,
            is SetBatterySaver,
            is LockScreen,
            is Screenshot,
            is AppPermission,
            is UiSteps,
            // 0.8 scaffold: tutte deterministiche (nessuna chiamata al modello).
            is Ask,
            is SetStored,
            is SetUserMode,
            is NotificationReply,
            is NotificationAction,
            is SendSms,
            is CallNumber,
            is SendIntent,
            is ScreenCall,
            -> ActionTier.DETERMINISTIC
        }

    @Serializable @SerialName(ActionTypeIds.SET_WIFI) data class SetWifi(val on: Boolean) : Action
    @Serializable @SerialName(ActionTypeIds.SET_BLUETOOTH) data class SetBluetooth(val on: Boolean) : Action

    /** Toggle dei DATI MOBILI via `svc data enable|disable`. Clone privilegiato di [SetWifi]:
     *  PRIVILEGED (Shizuku), nessun percorso app-normale. */
    @Serializable @SerialName(ActionTypeIds.SET_MOBILE_DATA) data class SetMobileData(val on: Boolean) : Action
    @Serializable @SerialName(ActionTypeIds.SET_DND) data class SetDnd(val mode: DndMode) : Action
    @Serializable @SerialName(ActionTypeIds.SET_RINGER) data class SetRinger(val mode: String) : Action
    @Serializable @SerialName(ActionTypeIds.LAUNCH_APP) data class LaunchApp(val pkg: String) : Action
    @Serializable @SerialName(ActionTypeIds.OPEN_URL) data class OpenUrl(val url: String) : Action
    @Serializable @SerialName(ActionTypeIds.SHOW_NOTIFICATION) data class ShowNotification(val title: String, val text: String) : Action
    @Serializable @SerialName(ActionTypeIds.TAP) data class Tap(val x: Int, val y: Int) : Action
    @Serializable @SerialName(ActionTypeIds.INPUT_TEXT) data class InputText(val text: String) : Action
    @Serializable @SerialName(ActionTypeIds.WHATSAPP_REPLY) data class WhatsAppReply(val text: String) : Action
    /** [captureAs] (P4 §2.2): se presente, lo stdout del comando è catturato nella variabile
     *  omonima con taint TAINTED. @EncodeDefault(NEVER): assente ⇒ byte v1 stabili. */
    @Serializable @SerialName(ActionTypeIds.RUN_SHELL)
    data class RunShell(
        val cmd: String,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val captureAs: String? = null,
    ) : Action

    /** Copia negli appunti il payload testuale del trigger (SMS o notifica), opzionalmente
     *  ridotto al primo capture group di una regex RE2 lineare (P2-3, OTP). Estrazione
     *  DETERMINISTICA: il testo non lascia mai il telefono. */
    @Serializable @SerialName(ActionTypeIds.COPY_TO_CLIPBOARD)
    data class CopyToClipboard(
        val extractionRegex: String? = null,
        /** 0.8.2: estrattore integrato al posto della regex; con [ClipboardExtract.OTP] la regex è null. */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val extract: ClipboardExtract? = null,
    ) : Action

    /** Copia negli appunti una stringa LETTERALE approvata. A differenza di [CopyToClipboard] non
     *  dipende dal trigger (nessun payload testuale richiesto): il campo [text] è il testo da
     *  copiare, interpolabile con `${'$'}{var}`. BASE: nessuno Shizuku, scrittura clipboard locale. */
    @Serializable @SerialName(ActionTypeIds.COPY_TEXT)
    data class CopyText(val text: String) : Action

    /** Imposta la SVEGLIA reale dell'app orologio via Intent `AlarmClock.ACTION_SET_ALARM`
     *  (NON una notifica). BASE: solo il permesso manifest normal `SET_ALARM`, nessuno Shizuku.
     *  Range validato: hour 0..23, minute 0..59. `skipUi` è un hint per non aprire l'app orologio. */
    @Serializable @SerialName(ActionTypeIds.SET_ALARM)
    data class SetAlarm(
        val hour: Int,
        val minute: Int,
        val label: String? = null,
        val skipUi: Boolean = true,
    ) : Action

    /** Avvia un TIMER reale via Intent `AlarmClock.ACTION_SET_TIMER`. BASE come [SetAlarm].
     *  Range validato: seconds 1..86400. */
    @Serializable @SerialName(ActionTypeIds.SET_TIMER)
    data class SetTimer(
        val seconds: Int,
        val label: String? = null,
        val skipUi: Boolean = true,
    ) : Action

    /** Volume per stream via `AudioManager.setStreamVolume`. BASE, nessun permesso: la gate DND
     *  ([BaseActionSurface.isDndPolicyGranted]) scatta solo se porta RING/NOTIFICATION a 0
     *  (silenziamento). `level` è ora una **percentuale 0..100** (non più un indice assoluto dello
     *  stream): l'executor la mappa sul massimo reale dello stream a runtime
     *  (`getStreamMaxVolume(stream)`), con 100 = massimo e ogni percentuale > 0 che non silenzia mai
     *  (minimo 1). Validato in 0..100. */
    @Serializable @SerialName(ActionTypeIds.SET_VOLUME)
    data class SetVolume(
        val stream: VolumeStream,
        val level: Int,
    ) : Action

    /** Torcia on/off via `CameraManager.setTorchMode` sulla camera con flash. BASE, nessun permesso
     *  (API 23+). Fallisce `torch_unavailable` se nessuna camera con flash o CameraAccessException. */
    @Serializable @SerialName(ActionTypeIds.SET_FLASHLIGHT)
    data class SetFlashlight(val on: Boolean) : Action

    /** Tema chiaro/scuro via `cmd uimode night no|yes|auto` (shell privilegiata, argv separati, mai
     *  `sh -c`). Clone privilegiato semplice di [SetMobileData]: PRIVILEGED (Shizuku), nessun
     *  percorso app-normale. [NightMode] è un enum CHIUSO → arg letterale, nessun campo testo. */
    @Serializable @SerialName(ActionTypeIds.SET_DARK_MODE)
    data class SetDarkMode(val mode: NightMode) : Action

    /** Apre una schermata Impostazioni via Intent `Settings.ACTION_*` mappato da un enum CHIUSO
     *  ([SettingsScreen]): nessuna action-string arbitraria (evita il routing-sink). BASE,
     *  `startActivity` NEW_TASK. `pkg` serve solo per [SettingsScreen.APP_DETAILS]. */
    @Serializable @SerialName(ActionTypeIds.OPEN_SETTINGS_SCREEN)
    data class OpenSettingsScreen(
        val screen: SettingsScreen,
        val pkg: String? = null,
    ) : Action

    /** Vibrazione one-shot via `Vibrator.vibrate(VibrationEffect.createOneShot)`. BASE, permesso
     *  normal `VIBRATE`. `durationMs` validato in 1..10000. */
    @Serializable @SerialName(ActionTypeIds.VIBRATE)
    data class Vibrate(val durationMs: Int) : Action

    /**
     * Pausa cooperativa dentro un programma P4. È interpretata dal [ProgramInterpreter], non da
     * Android/Shizuku: serve a rendere esprimibili sequenze temporali reali (per esempio torcia
     * on → wait 500 ms → off) senza attribuire una semantica sorprendente al delay fra i loop.
     */
    @Serializable @SerialName(ActionTypeIds.WAIT)
    data class Wait(val durationMs: Long) : Action

    /**
     * Scrittura PARAMETRICA di un'impostazione Android (`system|secure|global`) per chiave —
     * contraltare WRITE di [StateQuery.Setting]. È il pezzo di "libertà di automazione assoluta"
     * (direttiva D0 "limiti solo etici"): scrive QUALSIASI chiave, non un'allowlist curata.
     *
     * Sempre PRIVILEGED (Shizuku): `settings put` su secure/global non ha percorso app-normale.
     *
     * `namespace` resta un enum chiuso; `key` e `value` sono template fingerprintati e possono
     * interpolare variabili P4 secondo la postura centralizzata [TaintPolicy]. Restano sempre attive
     * la validazione post-risoluzione ([WriteSettingPolicy]: regex key, value bounded, caratteri di
     * controllo/NUL/newline rifiutati) e la costruzione ad argv separati.
     */
    @Serializable @SerialName(ActionTypeIds.WRITE_SETTING)
    data class WriteSetting(
        val namespace: SettingNamespace,
        val key: String,
        val value: String,
    ) : Action

    @Serializable @SerialName(ActionTypeIds.INVOKE_LLM)
    data class InvokeLlm(
        val goal: String,
        val contextSources: List<String>,
        val allowedTools: List<String>,   // MAI shell.run / automation.* (DraftValidator, spec §7)
        val replyTargetSender: Boolean,   // spec §10.4: destinatario vincolato al trigger.sender
        val timeoutMs: Long = 60_000,
        // Sink di consegna (#59). @EncodeDefault(NEVER): il ramo reply (default) NON serializza
        // questi campi, così i fingerprint v1 già approvati restano byte-for-byte stabili e le
        // regole reply esistenti non richiedono ri-approvazione. Solo LOCAL_NOTIFICATION li emette.
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val deliver: GenerativeDeliverMode = GenerativeDeliverMode.WHATSAPP_REPLY,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val notificationTitle: String? = null,
        // [captureAs] (P4 §2.2): output del modello catturato nella variabile omonima (taint
        // TAINTED). @EncodeDefault(NEVER): assente ⇒ i fingerprint v1 già approvati restano stabili.
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val captureAs: String? = null,
        /**
         * 0.8 scaffold ([FeatureGate.LLM_OUTPUT]): forma vincolata dell'uscita (una scelta, un numero,
         * un booleano). null = testo libero, come prima. @EncodeDefault(NEVER): assente ⇒ byte stabili.
         */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val output: OutputSpec? = null,
    ) : Action, GenerativeAction

    /**
     * Profilo P3 con stato minimo: a differenza di [InvokeLlm] non autorizza uno snapshot
     * generico. Ogni reader, tipo e classificazione entra nel fingerprint approvato.
     *
     * Tutti i campi wire sono obbligatori: una regola v1 non viene mai migrata aggiungendo
     * default o riscrivendone il fingerprint in silenzio.
     */
    @Serializable @SerialName(ActionTypeIds.INVOKE_LLM_V2)
    data class InvokeLlmV2(
        val goal: String,
        val stateContext: List<ApprovedStateContext>,
        val allowedTools: List<String>,
        val replyTargetSender: Boolean,
        val timeoutMs: Long,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val captureAs: String? = null,
    ) : Action, GenerativeAction

    /**
     * Control-flow strutturato P4 §2.3 (mai goto, mai eval): esegue [then] se [condition] è vera,
     * altrimenti [orElse]. NON implementa [GenerativeAction] (è un contenitore, non un'azione
     * generativa foglia). L'interprete deterministico (P4-B) cammina l'albero; qui è solo modello.
     */
    @Serializable @SerialName(ActionTypeIds.IF)
    data class If(
        val condition: FlowCondition,
        val then: List<Action>,
        val orElse: List<Action> = emptyList(),
    ) : Action

    /**
     * Ripetizione BOUNDED P4 §2.3: ri-valuta [condition] a ogni iterazione con stato aggiornato,
     * con [delayBetweenMs] fra i giri (0..3_600_000). Contatore + deadline dura impediscono i loop
     * infiniti.
     *
     * Il conteggio massimo è espresso da ESATTAMENTE UNO tra:
     * - [maxIterations]: intero letterale 1..1000 (invariante storico, wire byte-identico);
     * - [maxIterationsVar]: nome di una variabile NUMBER (es. un `random_int`) letta a runtime e
     *   clampata in 1..1000. Sblocca "gira ${'$'}{n} volte" con n dinamico.
     *
     * L'invariante XOR è imposto dal DraftValidator (statico) e dal ProgramInterpreter (fail-closed a
     * runtime). Entrambi @EncodeDefault(NEVER): un while con solo maxIterations serializza byte-identico
     * a P4-A (fingerprint v1 stabile), e maxIterationsVar è additivo, mai emesso quando assente.
     */
    @Serializable @SerialName(ActionTypeIds.WHILE)
    data class While(
        val condition: FlowCondition,
        val body: List<Action>,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val maxIterations: Int? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val maxIterationsVar: String? = null,
        val delayBetweenMs: Long = 0,
    ) : Action

    /**
     * Legge [text] ad alta voce con il motore di sintesi vocale del telefono (`TextToSpeech`). BASE,
     * nessun permesso. Il testo è un template SINK (`${'$'}{var}` ammesso anche con dati esterni, come una
     * notifica): resta sul telefono. Massimo 1000 caratteri nel template.
     */
    @Serializable @SerialName(ActionTypeIds.SPEAK)
    data class Speak(val text: String) : Action

    /** Tasto multimediale (riproduci, pausa, avanti, indietro) inviato al player attivo con
     *  `AudioManager.dispatchMediaKeyEvent`. BASE, nessun permesso. */
    @Serializable @SerialName(ActionTypeIds.MEDIA_CONTROL)
    data class MediaControl(val command: MediaCommand) : Action

    /**
     * Luminosità dello schermo via `Settings.System` (permesso speciale «Modifica impostazioni di
     * sistema», `WRITE_SETTINGS`). ESATTAMENTE UNO tra [level] (0..100, mappato su 0..255, passa alla
     * luminosità manuale) e [auto] (luminosità automatica on/off).
     */
    @Serializable @SerialName(ActionTypeIds.SET_BRIGHTNESS)
    data class SetBrightness(
        val level: Int? = null,
        val auto: Boolean? = null,
    ) : Action

    /** Rotazione automatica dello schermo on/off via `Settings.System.ACCELEROMETER_ROTATION`
     *  (permesso speciale `WRITE_SETTINGS`). */
    @Serializable @SerialName(ActionTypeIds.SET_ROTATION)
    data class SetRotation(val auto: Boolean) : Action

    /**
     * Chiamata HTTP verso un URL letterale. [url] e [headers] sono LETTERALI (nessun `${'$'}{…}`); i dati
     * esterni entrano solo nel [body], come contenuto di stringa JSON con escape se il content type è
     * JSON. Regole e limiti in [HttpRequestPolicy]. [contentType] null = quello dell'intestazione
     * `Content-Type` se c'è, altrimenti `text/plain`.
     */
    @Serializable @SerialName(ActionTypeIds.HTTP_REQUEST)
    data class HttpRequest(
        val method: HttpMethod,
        val url: String,
        val headers: Map<String, String>? = null,
        val body: String? = null,
        val contentType: String? = null,
        /**
         * 0.8 scaffold ([FeatureGate.HTTP_CAPTURE]): nome della variabile P4 che riceve la risposta.
         * Con [captureAs] l'azione è P4 e il valore catturato è TAINTED (viene da un server esterno).
         */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val captureAs: String? = null,
        /**
         * 0.8 scaffold ([FeatureGate.HTTP_CAPTURE]): JSON pointer (RFC 6901) nella risposta da catturare;
         * null = il corpo intero. Ha senso solo con [captureAs].
         */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val extract: String? = null,
        /**
         * 0.8 scaffold ([FeatureGate.HTTP_SECRETS]): intestazioni il cui valore viene dalla cassaforte
         * dei segreti del telefono. La regola porta solo i nomi; il valore non entra mai in una variabile.
         */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val secretHeaders: List<SecretRef>? = null,
        /** 0.8 scaffold ([FeatureGate.HTTP_SECRETS]): come [secretHeaders], per i parametri di query. */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val secretQuery: List<SecretRef>? = null,
    ) : Action

    /**
     * Controllo di un'app (0.5.1), PRIVILEGED: [AppControlOp.FORCE_STOP] = `am force-stop`,
     * [AppControlOp.FREEZE] = `pm disable-user` (l'app sparisce dal launcher e non parte più),
     * [AppControlOp.UNFREEZE] = `pm enable`. [pkg] è un package LETTERALE (mai `${'$'}{var}`): vietato su
     * Argus, sul launcher in uso e sui package di sistema essenziali ([PrivilegedActionPolicy]).
     */
    @Serializable @SerialName(ActionTypeIds.APP_CONTROL)
    data class AppControl(val pkg: String, val op: AppControlOp) : Action

    /** Modalità aereo on/off via `cmd connectivity airplane-mode`. PRIVILEGED. */
    @Serializable @SerialName(ActionTypeIds.SET_AIRPLANE)
    data class SetAirplane(val on: Boolean) : Action

    /** Servizi di localizzazione on/off via `cmd location set-location-enabled`. PRIVILEGED. */
    @Serializable @SerialName(ActionTypeIds.SET_LOCATION)
    data class SetLocation(val on: Boolean) : Action

    /** NFC on/off via `svc nfc`. PRIVILEGED; pubblicata solo se il telefono ha l'NFC. */
    @Serializable @SerialName(ActionTypeIds.SET_NFC)
    data class SetNfc(val on: Boolean) : Action

    /** Risparmio energetico on/off via `cmd power set-mode`. PRIVILEGED. */
    @Serializable @SerialName(ActionTypeIds.SET_BATTERY_SAVER)
    data class SetBatterySaver(val on: Boolean) : Action

    /** Spegne lo schermo e blocca il telefono (`input keyevent KEYCODE_SLEEP`). PRIVILEGED. */
    @Serializable @SerialName(ActionTypeIds.LOCK_SCREEN)
    data object LockScreen : Action

    /** Salva uno screenshot in Pictures/Argus (`screencap -p`). PRIVILEGED. Nessun campo. */
    @Serializable @SerialName(ActionTypeIds.SCREENSHOT)
    data object Screenshot : Action

    /**
     * Concede o revoca un permesso runtime a un'app (`pm grant|revoke`). PRIVILEGED. [pkg] e
     * [permission] sono LETTERALI approvati (mai `${'$'}{var}`); il permesso deve stare nell'elenco chiuso
     * dei permessi runtime ([PrivilegedActionPolicy.RUNTIME_PERMISSIONS]); vietato su Argus.
     */
    @Serializable @SerialName(ActionTypeIds.APP_PERMISSION)
    data class AppPermission(val pkg: String, val permission: String, val grant: Boolean) : Action
    /**
     * Macro di passi sull'interfaccia (0.5.1, computer-use lento via servizio di Accessibilità): l'AI
     * la COMPILA, il motore la esegue allo scatto senza AI. [pkg] è l'app da aprire prima dei passi
     * (null = schermo attuale). I passi hanno vocabolario chiuso ([UiStep]), al massimo
     * [UiStepsPolicy.MAX_STEPS], e la macro intera dura al massimo [UiStepsPolicy.MAX_MACRO_MS].
     * Un passo che non trova l'elemento ferma la macro: mai un clic «a caso». Vietata su Argus stesso e
     * sulle schermate di sicurezza di sistema ([UiStepsPolicy.isForbiddenPackage]).
     */
    @Serializable @SerialName(ActionTypeIds.UI_STEPS)
    data class UiSteps(
        val pkg: String? = null,
        val steps: List<UiStep>,
    ) : Action

    // ---------------------------------------------------------------------------------------------
    // 0.8 scaffold. Ogni tipo qui sotto è nel modello, nel fingerprint e nella resa, ma è SPENTO: il
    // validator lo rifiuta con `not_available_yet` finché il suo [FeatureGate] è off, e l'esecutore e
    // l'interpolatore falliscono chiusi con lo stesso codice. Chi lo implementa accende il suo gate.
    // ---------------------------------------------------------------------------------------------

    /**
     * Chiede all'utente con una notifica che ha un pulsante per ogni scelta ([FeatureGate.ACTION_ASK]).
     * [prompt] è il testo della domanda, un template SINK. [choices] sono le etichette letterali dei
     * pulsanti; la scelta toccata viene catturata come testo nella variabile P4 [captureAs]. Senza
     * risposta entro [timeoutMs] vale [defaultChoice] (che deve essere una delle [choices]); se è null
     * la variabile resta non assegnata e il programma si ferma. P4 (cattura).
     */
    @Serializable @SerialName(ActionTypeIds.ASK)
    data class Ask(
        val prompt: String,
        val choices: List<String>,
        val captureAs: String,
        val timeoutMs: Long = 120_000,
        val defaultChoice: String? = null,
    ) : Action

    /**
     * Cambia un valore conservato fra le esecuzioni ([FeatureGate.ACTION_SET_STORED]). [key] è il nome
     * letterale del valore; [op] SET scrive [value], INCREMENT lo somma (numerico, default 1), TOGGLE
     * inverte un booleano, CLEAR lo cancella. [value] è un template SINK; null per TOGGLE e CLEAR. P4.
     * [valueType] è il tipo che SET scrive (null = testo); per le altre operazioni resta null.
     * La semantica delle operazioni è in [StoredValueOps.plan].
     */
    @Serializable @SerialName(ActionTypeIds.SET_STORED)
    data class SetStored(
        val key: String,
        val op: StoredOp,
        val value: String? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val valueType: StateValueType? = null,
    ) : Action

    /**
     * Imposta la modalità utente corrente (per esempio «lavoro», «casa») ([FeatureGate.ACTION_SET_USER_MODE]).
     * [mode] è letterale. Il cambio è un evento per i trigger `user_mode_changed`.
     */
    @Serializable @SerialName(ActionTypeIds.SET_USER_MODE)
    data class SetUserMode(val mode: String) : Action

    /**
     * Risponde alla notifica che ha fatto scattare la regola, per le app di messaggi diverse da WhatsApp
     * ([FeatureGate.ACTION_NOTIFICATION_REPLY]), con il RemoteInput della notifica. [text] è un template
     * SINK, come in [WhatsAppReply].
     */
    @Serializable @SerialName(ActionTypeIds.NOTIFICATION_REPLY)
    data class NotificationReply(val text: String) : Action

    /**
     * Agisce sulla notifica che ha fatto scattare la regola ([FeatureGate.ACTION_NOTIFICATION_ACTION]):
     * DISMISS la toglie, SNOOZE la rimanda di [snoozeMinutes], CLICK tocca il pulsante della notifica il
     * cui testo è esattamente [label] (letterale).
     */
    @Serializable @SerialName(ActionTypeIds.NOTIFICATION_ACTION)
    data class NotificationAction(
        val op: NotificationActionOp,
        val label: String? = null,
        val snoozeMinutes: Int? = null,
    ) : Action

    /**
     * Invia un SMS ([FeatureGate.ACTION_SEND_SMS]). [number] è un numero letterale oppure ESATTAMENTE un
     * segnaposto `${'$'}{var}` legato al numero di chi ha chiamato o scritto (trigger `phone_state`), ricontrollato
     * dopo la sostituzione ([TelephonyActionPolicy]); [text] è un template SINK.
     */
    @Serializable @SerialName(ActionTypeIds.SEND_SMS)
    data class SendSms(val number: String, val text: String) : Action

    /** Avvia una chiamata al numero letterale [number] ([FeatureGate.ACTION_CALL_NUMBER]). */
    @Serializable @SerialName(ActionTypeIds.CALL_NUMBER)
    data class CallNumber(val number: String) : Action

    /**
     * Invia un Intent Android ([FeatureGate.ACTION_SEND_INTENT]): [kind] dice se come broadcast, activity
     * o service. [action], [pkg], [cls], [data] (URI) e [mimeType] sono letterali; negli [extras] solo il
     * valore degli extra STRING è un template AUTHORITY.
     */
    @Serializable @SerialName(ActionTypeIds.SEND_INTENT)
    data class SendIntent(
        val kind: IntentKind,
        val action: String? = null,
        val pkg: String? = null,
        val cls: String? = null,
        val data: String? = null,
        val mimeType: String? = null,
        val extras: List<IntentExtra> = emptyList(),
    ) : Action

    /**
     * Decide in modo sincrono una chiamata in arrivo ([FeatureGate.ACTION_SCREEN_CALL]): REJECT la
     * rifiuta, SILENCE la silenzia. Ha senso solo con un trigger di chiamata in arrivo. Con
     * [onlyUnknownCallers] vale solo per chi non è nei contatti (un numero nascosto conta come sconosciuto).
     */
    @Serializable @SerialName(ActionTypeIds.SCREEN_CALL)
    data class ScreenCall(
        val op: ScreenCallOp,
        // Assente = tutti i chiamanti: i byte (e l'impronta) di `{"type":"screen_call","op":…}` non cambiano.
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val onlyUnknownCallers: Boolean = false,
    ) : Action
}

/** Visita iterativa: il tier non può causare stack overflow su un albero non ancora validato. */
private fun containsGenerative(actions: List<Action>): Boolean {
    val pending = ArrayDeque<Action>()
    actions.forEach(pending::addLast)
    while (pending.isNotEmpty()) {
        when (val action = pending.removeFirst()) {
            is Action.InvokeLlm, is Action.InvokeLlmV2 -> return true
            is Action.If -> {
                action.then.forEach(pending::addLast)
                action.orElse.forEach(pending::addLast)
            }
            is Action.While -> action.body.forEach(pending::addLast)
            else -> Unit
        }
    }
    return false
}

/** Metadati approvati per un singolo valore locale inviato al Brain configurato. */
@Serializable
data class ApprovedStateContext(
    val query: StateQuery,
    val valueType: StateValueType,
    val policyVersion: Int,
    val integrity: IntegrityLabel,
    val confidentiality: ConfidentialityLabel,
)

/** Classificazione minima fail-closed: il compilatore può alzarla, mai abbassarla. */
object StateContextClassification {
    const val MAX_QUERIES = 16

    fun minimumConfidentiality(query: StateQuery): ConfidentialityLabel = when (query) {
        is StateQuery.Builtin -> ConfidentialityLabel.PRIVATE
        is StateQuery.Setting,
        is StateQuery.SystemProperty,
        is StateQuery.Sysfs,
        is StateQuery.DumpsysField,
        -> ConfidentialityLabel.SECRET
    }

    fun covers(actual: ConfidentialityLabel, minimum: ConfidentialityLabel): Boolean =
        actual.ordinal >= minimum.ordinal

    fun validValueType(query: StateQuery, valueType: StateValueType): Boolean =
        (query as? StateQuery.Builtin)?.let { builtin ->
            when (builtin.key) {
                StateKeys.BATTERY -> valueType == StateValueType.NUMBER
                StateKeys.CHARGING -> valueType == StateValueType.BOOLEAN
                else -> valueType == StateValueType.TEXT
            }
        } ?: true
}
