package dev.argus.engine.model

/** Identificatori stabili persistiti insieme allo snapshot approvato. */
object CapabilityIds {
    const val TRIGGER_TIME = "trigger.time"
    // Trigger immediato "fire una-volta all'arm": nessun scheduling OS, nessun grant particolare.
    const val TRIGGER_IMMEDIATE = "trigger.immediate"
    const val TRIGGER_GEOFENCE = "trigger.geofence"
    const val TRIGGER_NOTIFICATION = "trigger.notification"
    // Granulari per evento: i grant OS differiscono (RECEIVE_SMS vs READ_PHONE_STATE).
    const val TRIGGER_PHONE_SMS = "trigger.phone_state.sms"
    const val TRIGGER_PHONE_CALL = "trigger.phone_state.call"
    // Granulari per medium: Bluetooth ha un grant runtime distinto, mentre l'identità Wi-Fi
    // (SSID) richiede accesso location e non deve bloccare una regola Wi-Fi generica.
    const val TRIGGER_CONNECTIVITY_WIFI = "trigger.connectivity.wifi"
    const val TRIGGER_CONNECTIVITY_WIFI_IDENTITY = "trigger.connectivity.wifi.identity"
    const val TRIGGER_CONNECTIVITY_BT = "trigger.connectivity.bt"
    const val TRIGGER_CONNECTIVITY_POWER = "trigger.connectivity.power"

    fun triggerSensor(kind: SensorKind): String = "trigger.sensor.${kind.wireName}"

    // 0.4.1: trigger senza Shizuku. Receiver dinamici della sentinella in primo piano; nessun
    // permesso runtime dedicato, quindi li pubblica il probe e li richiede la regola (come il Wi-Fi).
    const val TRIGGER_SCREEN = "trigger.screen"
    const val TRIGGER_BATTERY = "trigger.battery"
    const val TRIGGER_AUDIO_OUTPUT = "trigger.audio_output"
    const val TRIGGER_MODE_CHANGED = "trigger.mode_changed"
    const val TRIGGER_MEDIA = "trigger.media"

    // Filtro SIM di phone_state: ha senso solo su un telefono con più di uno slot.
    const val TRIGGER_PHONE_SIM = "trigger.phone_state.sim"

    // 0.4.1: avvio manuale. Nessuna dipendenza OS né grant: come l'immediato, sempre disponibile.
    const val TRIGGER_MANUAL = "trigger.manual"

    // 0.5.1: app aperta/chiusa. Si legge da UsageStatsManager: serve l'accesso ai dati di utilizzo.
    const val TRIGGER_APP_EVENT = "trigger.app_event"

    const val STATE_FOREGROUND_APP = "state.foreground_app"
    const val STATE_LOCATION = "state.location"
    const val STATE_READER_BUILTIN = "state.reader.builtin"
    const val STATE_READER_SETTING = "state.reader.setting"
    const val STATE_READER_SYSTEM_PROPERTY = "state.reader.system_property"
    const val STATE_READER_SYSFS = "state.reader.sysfs"
    const val STATE_READER_DUMPSYS_FIELD = "state.reader.dumpsys_field"

    const val ACTION_SET_WIFI = "action.set_wifi"
    const val ACTION_SET_BLUETOOTH = "action.set_bluetooth"
    const val ACTION_SET_MOBILE_DATA = "action.set_mobile_data"
    const val ACTION_SET_DND = "action.set_dnd"
    const val ACTION_SET_RINGER = "action.set_ringer"
    const val ACTION_LAUNCH_APP = "action.launch_app"
    const val ACTION_OPEN_URL = "action.open_url"
    const val ACTION_SHOW_NOTIFICATION = "action.show_notification"
    const val ACTION_TAP = "action.tap"
    const val ACTION_INPUT_TEXT = "action.input_text"
    const val ACTION_WHATSAPP_REPLY = "action.whatsapp_reply"
    const val ACTION_RUN_SHELL = "action.run_shell"
    const val ACTION_COPY_TO_CLIPBOARD = "action.copy_to_clipboard"
    const val ACTION_COPY_TEXT = "action.copy_text"
    const val ACTION_SET_ALARM = "action.set_alarm"
    const val ACTION_SET_TIMER = "action.set_timer"
    const val ACTION_SET_VOLUME = "action.set_volume"
    const val ACTION_SET_FLASHLIGHT = "action.set_flashlight"
    const val ACTION_SET_DARK_MODE = "action.set_dark_mode"
    const val ACTION_OPEN_SETTINGS_SCREEN = "action.open_settings_screen"
    const val ACTION_VIBRATE = "action.vibrate"
    const val ACTION_WRITE_SETTING = "action.write_setting"
    const val ACTION_INVOKE_LLM = "action.invoke_llm"
    const val ACTION_SPEAK = "action.speak"
    const val ACTION_MEDIA_CONTROL = "action.media_control"
    const val ACTION_SET_BRIGHTNESS = "action.set_brightness"
    const val ACTION_SET_ROTATION = "action.set_rotation"
    const val ACTION_HTTP_REQUEST = "action.http_request"
    const val ACTION_UI_STEPS = "action.ui_steps"

    // 0.5.1: azioni privilegiate tipizzate. Stesso gate famiglia delle altre privilegiate (Shizuku, Sui
    // o root verificato); set_nfc esiste solo sui telefoni con l'NFC (lo decide il probe).
    const val ACTION_APP_CONTROL = "action.app_control"
    const val ACTION_SET_AIRPLANE = "action.set_airplane"
    const val ACTION_SET_LOCATION = "action.set_location"
    const val ACTION_SET_NFC = "action.set_nfc"
    const val ACTION_SET_BATTERY_SAVER = "action.set_battery_saver"
    const val ACTION_LOCK_SCREEN = "action.lock_screen"
    const val ACTION_SCREENSHOT = "action.screenshot"
    const val ACTION_APP_PERMISSION = "action.app_permission"

    // 0.8 scaffold: una capability per famiglia nuova. Il probe le dà tutte non disponibili
    // (`BlockCause.NOT_AVAILABLE_YET`) finché il loro engineer non le implementa. I sensori shake e
    // flip_face_down usano `triggerSensor(kind)`; weekday non ne ha (orologio del motore, come time_window).
    const val RULE_CONFIRM = "rule.confirm"
    const val RULE_EXIT = "rule.exit"
    const val TRIGGER_CALENDAR_EVENT = "trigger.calendar_event"
    const val TRIGGER_NFC_TAG = "trigger.nfc_tag"
    const val TRIGGER_NEXT_ALARM = "trigger.next_alarm"
    const val TRIGGER_APP_USAGE = "trigger.app_usage"
    const val TRIGGER_USER_MODE_CHANGED = "trigger.user_mode_changed"
    const val TRIGGER_INTENT_RECEIVED = "trigger.intent_received"
    const val STATE_WIFI_CONNECTED = "state.wifi_connected"
    const val STATE_BLUETOOTH_CONNECTED = "state.bluetooth_connected"
    const val STATE_HEADSET_CONNECTED = "state.headset_connected"
    const val STATE_CALENDAR_BUSY = "state.calendar_busy"
    /** Valori conservati: condizione `stored_compare` e variabile `stored`. */
    const val STATE_STORED = "state.stored"
    const val STATE_USER_MODE = "state.user_mode"
    const val ACTION_ASK = "action.ask"
    const val ACTION_SET_STORED = "action.set_stored"
    const val ACTION_SET_USER_MODE = "action.set_user_mode"
    const val ACTION_NOTIFICATION_REPLY = "action.notification_reply"
    const val ACTION_NOTIFICATION_ACTION = "action.notification_action"
    const val ACTION_SEND_SMS = "action.send_sms"
    const val ACTION_CALL_NUMBER = "action.call_number"
    const val ACTION_SEND_INTENT = "action.send_intent"
    /** `send_intent` di tipo SERVICE: solo con un backend privilegiato (Shizuku, Sui o root). */
    const val ACTION_SEND_INTENT_SERVICE = "action.send_intent.service"
    const val ACTION_SCREEN_CALL = "action.screen_call"
    /** `screen_call` solo per chi non è nei contatti: serve leggere i contatti. */
    const val ACTION_SCREEN_CALL_CONTACTS = "action.screen_call.contacts"
    /** `http_request` con intestazioni o parametri dalla cassaforte dei segreti. */
    const val ACTION_HTTP_REQUEST_SECRETS = "action.http_request.secrets"

    fun state(key: String): String = "state.$key"
}

/**
 * Derivazione chiusa dei requisiti runtime. È parte del contratto approvato: se questa
 * mappa o i dati eseguibili cambiano, la regola deve essere rivalidata dall'utente.
 */
object CapabilityRequirements {
    fun derive(
        trigger: Trigger,
        actions: List<Action>,
        conditions: Condition? = null,
        vars: List<VarBinding> = emptyList(),
        // 0.8 scaffold: null per ogni regola esistente, quindi i requisiti derivati non cambiano.
        confirm: ConfirmSpec? = null,
        exit: ExitSpec? = null,
    ): Set<String> = buildSet {
        addAll(forTrigger(trigger))
        conditions?.let { addAll(forCondition(it)) }
        actions.forEach { addAll(forAction(it)) }
        // Le variabili di stato leggono il device come i reader di P3: ne ereditano la capability
        // di famiglia (fail-closed: un binding State richiede il grant del suo reader).
        vars.forEach { addAll(forVarBinding(it)) }
        confirm?.let { add(CapabilityIds.RULE_CONFIRM) }
        exit?.let { span ->
            add(CapabilityIds.RULE_EXIT)
            addAll(forTrigger(span.trigger))
            span.actions.forEach { addAll(forAction(it)) }
            // Un'impostazione scritta all'inizio si rilegge col lettore di stato prima di cambiarla, per rimetterla.
            if (span.restore && writesSetting(actions)) add(CapabilityIds.STATE_READER_SETTING)
        }
    }

    private fun writesSetting(actions: List<Action>): Boolean {
        val pending = ArrayDeque(actions)
        var visited = 0
        while (pending.isNotEmpty() && visited++ < 4_096) {
            when (val action = pending.removeFirst()) {
                is Action.WriteSetting -> return true
                is Action.If -> {
                    pending.addAll(action.then)
                    pending.addAll(action.orElse)
                }
                is Action.While -> pending.addAll(action.body)
                else -> Unit
            }
        }
        return false
    }

    /** Requisiti di una bozza, con tutti i suoi campi eseguibili. */
    fun derive(draft: AutomationDraft): Set<String> =
        derive(draft.trigger, draft.actions, draft.conditions, draft.vars, draft.confirm, draft.exit)

    /** Requisiti di una regola ricalcolati dai suoi campi eseguibili (non dallo snapshot salvato). */
    fun derive(automation: Automation): Set<String> = derive(
        automation.trigger,
        automation.actions,
        automation.conditions,
        automation.vars,
        automation.confirm,
        automation.exit,
    )

    private fun forVarBinding(binding: VarBinding): Set<String> = when (binding) {
        is VarBinding.State -> setOf(binding.query.family.capabilityId)
        // Letterali e payload del trigger non richiedono capability aggiuntive: il payload viaggia
        // già col trigger (la cui capability è derivata da forTrigger).
        is VarBinding.Literal, is VarBinding.TriggerPayload, is VarBinding.RandomInt -> emptySet()
        // L'ora attuale la dà l'orologio del motore: nessuna capability.
        is VarBinding.ClockTime -> emptySet()
        is VarBinding.Stored -> setOf(CapabilityIds.STATE_STORED)
    }

    private fun forTrigger(trigger: Trigger): Set<String> = when (trigger) {
        is Trigger.Time -> setOf(CapabilityIds.TRIGGER_TIME)
        is Trigger.Immediate -> setOf(CapabilityIds.TRIGGER_IMMEDIATE)
        // La registrazione è OS-managed e non legge DeviceState/Shizuku. STATE_LOCATION serve
        // solo a una Condition.LocationIn, derivata separatamente qui sotto.
        is Trigger.Geofence -> setOf(CapabilityIds.TRIGGER_GEOFENCE)
        is Trigger.Notification -> setOf(CapabilityIds.TRIGGER_NOTIFICATION)
        is Trigger.PhoneState -> buildSet {
            when (trigger.event) {
                PhoneEvent.SMS_RECEIVED -> add(CapabilityIds.TRIGGER_PHONE_SMS)
                PhoneEvent.INCOMING_CALL, PhoneEvent.CALL_ENDED, PhoneEvent.MISSED_CALL ->
                    add(CapabilityIds.TRIGGER_PHONE_CALL)
            }
            // Solo con il filtro: una regola senza `sim` mantiene i requisiti di prima.
            if (trigger.sim != null) add(CapabilityIds.TRIGGER_PHONE_SIM)
        }
        is Trigger.Connectivity -> when (trigger.medium) {
            ConnMedium.WIFI -> buildSet {
                add(CapabilityIds.TRIGGER_CONNECTIVITY_WIFI)
                if (trigger.match != null) add(CapabilityIds.TRIGGER_CONNECTIVITY_WIFI_IDENTITY)
            }
            ConnMedium.BT -> setOf(CapabilityIds.TRIGGER_CONNECTIVITY_BT)
            ConnMedium.POWER -> setOf(CapabilityIds.TRIGGER_CONNECTIVITY_POWER)
        }
        is Trigger.Sensor -> setOf(CapabilityIds.triggerSensor(trigger.kind))
        is Trigger.Screen -> setOf(CapabilityIds.TRIGGER_SCREEN)
        is Trigger.Battery -> setOf(CapabilityIds.TRIGGER_BATTERY)
        is Trigger.AudioOutput -> setOf(CapabilityIds.TRIGGER_AUDIO_OUTPUT)
        is Trigger.ModeChanged -> setOf(CapabilityIds.TRIGGER_MODE_CHANGED)
        is Trigger.Media -> setOf(CapabilityIds.TRIGGER_MEDIA)
        is Trigger.Manual -> setOf(CapabilityIds.TRIGGER_MANUAL)
        is Trigger.AppEvent -> setOf(CapabilityIds.TRIGGER_APP_EVENT)
        is Trigger.CalendarEvent -> setOf(CapabilityIds.TRIGGER_CALENDAR_EVENT)
        is Trigger.NfcTag -> setOf(CapabilityIds.TRIGGER_NFC_TAG)
        is Trigger.NextAlarm -> setOf(CapabilityIds.TRIGGER_NEXT_ALARM)
        is Trigger.AppUsage -> setOf(CapabilityIds.TRIGGER_APP_USAGE)
        is Trigger.UserModeChanged -> setOf(CapabilityIds.TRIGGER_USER_MODE_CHANGED)
        is Trigger.IntentReceived -> setOf(CapabilityIds.TRIGGER_INTENT_RECEIVED)
    }

    private fun forCondition(condition: Condition): Set<String> = when (condition) {
        is Condition.TimeWindow, is Condition.BooleanLiteral -> emptySet()
        is Condition.StateEquals -> setOf(CapabilityIds.state(condition.key))
        is Condition.StateCompare -> setOf(condition.query.family.capabilityId)
        is Condition.AppInForeground -> setOf(CapabilityIds.STATE_FOREGROUND_APP)
        is Condition.LocationIn -> setOf(CapabilityIds.STATE_LOCATION)
        is Condition.And -> condition.all.flatMapTo(linkedSetOf(), ::forCondition)
        is Condition.Or -> condition.any.flatMapTo(linkedSetOf(), ::forCondition)
        is Condition.Not -> forCondition(condition.cond)
        // Le var vivono nello scope di esecuzione: nessuna capability OS per confrontarle.
        is Condition.VarCompare -> emptySet()
        // Il giorno lo dà l'orologio del motore, come per time_window.
        is Condition.Weekday -> emptySet()
        // Con il nome della rete serve anche l'identità Wi-Fi del trigger connectivity: stessi permessi di posizione.
        is Condition.WifiConnected -> if (condition.ssid == null) {
            setOf(CapabilityIds.STATE_WIFI_CONNECTED)
        } else {
            setOf(CapabilityIds.STATE_WIFI_CONNECTED, CapabilityIds.TRIGGER_CONNECTIVITY_WIFI_IDENTITY)
        }
        is Condition.BluetoothConnected -> setOf(CapabilityIds.STATE_BLUETOOTH_CONNECTED)
        is Condition.HeadsetConnected -> setOf(CapabilityIds.STATE_HEADSET_CONNECTED)
        is Condition.CalendarBusy -> setOf(CapabilityIds.STATE_CALENDAR_BUSY)
        is Condition.StoredCompare -> setOf(CapabilityIds.STATE_STORED)
        is Condition.UserModeIs -> setOf(CapabilityIds.STATE_USER_MODE)
    }

    private fun forAction(action: Action): Set<String> = when (action) {
        is Action.SetWifi -> setOf(CapabilityIds.ACTION_SET_WIFI)
        is Action.SetBluetooth -> setOf(CapabilityIds.ACTION_SET_BLUETOOTH)
        is Action.SetMobileData -> setOf(CapabilityIds.ACTION_SET_MOBILE_DATA)
        is Action.SetDnd -> setOf(CapabilityIds.ACTION_SET_DND)
        is Action.SetRinger -> setOf(CapabilityIds.ACTION_SET_RINGER)
        is Action.LaunchApp -> setOf(CapabilityIds.ACTION_LAUNCH_APP)
        is Action.OpenUrl -> setOf(CapabilityIds.ACTION_OPEN_URL)
        is Action.ShowNotification -> setOf(CapabilityIds.ACTION_SHOW_NOTIFICATION)
        is Action.Tap -> setOf(CapabilityIds.ACTION_TAP)
        is Action.InputText -> setOf(CapabilityIds.ACTION_INPUT_TEXT)
        is Action.WhatsAppReply -> setOf(CapabilityIds.ACTION_WHATSAPP_REPLY)
        is Action.RunShell -> setOf(CapabilityIds.ACTION_RUN_SHELL)
        is Action.CopyToClipboard -> setOf(CapabilityIds.ACTION_COPY_TO_CLIPBOARD)
        is Action.CopyText -> setOf(CapabilityIds.ACTION_COPY_TEXT)
        is Action.SetAlarm -> setOf(CapabilityIds.ACTION_SET_ALARM)
        is Action.SetTimer -> setOf(CapabilityIds.ACTION_SET_TIMER)
        is Action.SetVolume -> setOf(CapabilityIds.ACTION_SET_VOLUME)
        is Action.SetFlashlight -> setOf(CapabilityIds.ACTION_SET_FLASHLIGHT)
        // Tema scuro: gate famiglia PRIVILEGED (pubblicato solo con Shizuku), come set_mobile_data.
        is Action.SetDarkMode -> setOf(CapabilityIds.ACTION_SET_DARK_MODE)
        is Action.OpenSettingsScreen -> setOf(CapabilityIds.ACTION_OPEN_SETTINGS_SCREEN)
        is Action.Vibrate -> setOf(CapabilityIds.ACTION_VIBRATE)
        is Action.Speak -> setOf(CapabilityIds.ACTION_SPEAK)
        is Action.MediaControl -> setOf(CapabilityIds.ACTION_MEDIA_CONTROL)
        // Luminosità e rotazione richiedono il permesso speciale «Modifica impostazioni di sistema»:
        // il probe le pubblica solo se concesso.
        is Action.SetBrightness -> setOf(CapabilityIds.ACTION_SET_BRIGHTNESS)
        is Action.SetRotation -> setOf(CapabilityIds.ACTION_SET_ROTATION)
        // 0.8 scaffold: con intestazioni o parametri segreti serve anche la cassaforte.
        is Action.HttpRequest -> if (action.secretHeaders.isNullOrEmpty() && action.secretQuery.isNullOrEmpty()) {
            setOf(CapabilityIds.ACTION_HTTP_REQUEST)
        } else {
            setOf(CapabilityIds.ACTION_HTTP_REQUEST, CapabilityIds.ACTION_HTTP_REQUEST_SECRETS)
        }
        is Action.AppControl -> setOf(CapabilityIds.ACTION_APP_CONTROL)
        is Action.SetAirplane -> setOf(CapabilityIds.ACTION_SET_AIRPLANE)
        is Action.SetLocation -> setOf(CapabilityIds.ACTION_SET_LOCATION)
        is Action.SetNfc -> setOf(CapabilityIds.ACTION_SET_NFC)
        is Action.SetBatterySaver -> setOf(CapabilityIds.ACTION_SET_BATTERY_SAVER)
        is Action.LockScreen -> setOf(CapabilityIds.ACTION_LOCK_SCREEN)
        is Action.Screenshot -> setOf(CapabilityIds.ACTION_SCREENSHOT)
        is Action.AppPermission -> setOf(CapabilityIds.ACTION_APP_PERMISSION)
        // 0.5.1: serve il servizio di Accessibilità di Argus acceso (il probe lo pubblica solo allora).
        is Action.UiSteps -> setOf(CapabilityIds.ACTION_UI_STEPS)
        // 0.8 scaffold: una capability per azione.
        is Action.Ask -> setOf(CapabilityIds.ACTION_ASK)
        is Action.SetStored -> setOf(CapabilityIds.ACTION_SET_STORED)
        is Action.SetUserMode -> setOf(CapabilityIds.ACTION_SET_USER_MODE)
        is Action.NotificationReply -> setOf(CapabilityIds.ACTION_NOTIFICATION_REPLY)
        is Action.NotificationAction -> setOf(CapabilityIds.ACTION_NOTIFICATION_ACTION)
        is Action.SendSms -> setOf(CapabilityIds.ACTION_SEND_SMS)
        is Action.CallNumber -> setOf(CapabilityIds.ACTION_CALL_NUMBER)
        is Action.SendIntent -> if (action.kind == IntentKind.SERVICE) {
            setOf(CapabilityIds.ACTION_SEND_INTENT, CapabilityIds.ACTION_SEND_INTENT_SERVICE)
        } else {
            setOf(CapabilityIds.ACTION_SEND_INTENT)
        }
        is Action.ScreenCall -> if (action.onlyUnknownCallers) {
            setOf(CapabilityIds.ACTION_SCREEN_CALL, CapabilityIds.ACTION_SCREEN_CALL_CONTACTS)
        } else {
            setOf(CapabilityIds.ACTION_SCREEN_CALL)
        }
        // Pausa cooperativa interna all'interprete: nessuna capability OS.
        is Action.Wait -> emptySet()
        // Come i reader parametrici (che gatano sulla famiglia, non sul singolo canonicalId):
        // il gate runtime è la famiglia ACTION_WRITE_SETTING (pubblicata dal probe solo con
        // Shizuku), mentre il binding per-chiave namespace|key|value è nel fingerprint approvato
        // (ApprovalFingerprints serializza l'azione letterale) e in WriteSettingPolicy.canonicalId.
        // Un canonicalId per-chiave NON entra qui: il CapabilityReconciler lo troverebbe sempre
        // "structurally missing" (il probe non può enumerare ogni chiave) e metterebbe la regola in
        // needsReview permanente. Ogni cambio di chiave/valore cambia comunque il fingerprint →
        // FirePolicy blocca con approval_fingerprint_mismatch finché non c'è nuova approvazione.
        is Action.WriteSetting -> setOf(CapabilityIds.ACTION_WRITE_SETTING)
        is Action.InvokeLlm -> buildSet {
            add(CapabilityIds.ACTION_INVOKE_LLM)
            when (action.deliver) {
                GenerativeDeliverMode.WHATSAPP_REPLY -> {
                    addAll(action.allowedTools)
                    if (GenerativeContract.CONTEXT_STATE in action.contextSources) {
                        add(GenerativeContract.TOOL_STATE_READ)
                    }
                }
                // Sink notifica (#59): serve il permesso notifiche (ACTION_SHOW_NOTIFICATION),
                // più gli eventuali tool di contesto (web.search). Mai whatsapp_reply.
                GenerativeDeliverMode.LOCAL_NOTIFICATION -> {
                    add(CapabilityIds.ACTION_SHOW_NOTIFICATION)
                    addAll(action.allowedTools)
                    if (GenerativeContract.CONTEXT_STATE in action.contextSources) {
                        add(GenerativeContract.TOOL_STATE_READ)
                    }
                }
                // Sink interno P4: nessun listener/reply/notifica, solo stato e web opzionali.
                GenerativeDeliverMode.CAPTURE_ONLY -> {
                    addAll(action.allowedTools)
                    if (GenerativeContract.CONTEXT_STATE in action.contextSources) {
                        add(GenerativeContract.TOOL_STATE_READ)
                    }
                }
            }
        }
        is Action.InvokeLlmV2 -> buildSet {
            add(CapabilityIds.ACTION_INVOKE_LLM)
            addAll(action.allowedTools)
            action.stateContext.forEach { add(it.query.family.capabilityId) }
        }
        // Contenitori control-flow: uniscono le capability della condizione di flusso e di TUTTE le
        // azioni annidate (fail-closed: un while { run_shell } richiede comunque ACTION_RUN_SHELL).
        is Action.If -> buildSet {
            addAll(forCondition(action.condition))
            action.then.forEach { addAll(forAction(it)) }
            action.orElse.forEach { addAll(forAction(it)) }
        }
        is Action.While -> buildSet {
            addAll(forCondition(action.condition))
            action.body.forEach { addAll(forAction(it)) }
        }
    }
}
