package dev.argus.ui.presentation

import dev.argus.engine.safety.ValidationIssue

/**
 * B9 · Motivi leggibili per ogni codice di validazione, conflitto o arm, in EN e IT.
 *
 * Il validator emette codici stabili (vocabolario chiuso) con un messaggio diagnostico italiano; la
 * UI non deve mai mostrare quel messaggio a chi usa l'app in inglese né un "codice con spazi". Qui
 * ogni codice ha il suo testo per lingua. Un codice sconosciuto (versione futura, dato corrotto)
 * produce un testo generico localizzato col codice tra parentesi: mai vuoto, mai un'eccezione.
 *
 * Copertura: `ValidationMessagesTest` legge il sorgente di DraftValidator, ConflictDetector,
 * Approval e ApprovalFlow ed esige che ogni codice emesso sia in tabella.
 *
 * Pura logica JVM: nessuna risorsa Android.
 */
object ValidationMessages {

    private class Text(val en: String, val it: String)

    private fun t(en: String, it: String) = Text(en, it)

    /** Codici il cui [ValidationIssue.detail] completa il testo (capability, famiglia reader, tipo). */
    private val DETAIL_CODES = setOf(
        "capability_unavailable",
        "capability_temporarily_unavailable",
        "state_query_unavailable",
        "state_query_type_mismatch",
        "app_not_installed",
        "app_control_freeze_system",
        "secret_missing",
        "not_available_yet",
        // 0.8: il dettaglio è il nome della modalità che manca.
        "user_mode_unknown",
    )

    /** Codici d'errore di un passo di macro: il [ValidationIssue.detail] è il numero del passo, che si antepone. */
    private val STEP_CODES = setOf(
        "ui_step_wait_no_target",
        "ui_step_selector_missing",
        "ui_step_selector_empty",
        "ui_step_selector_too_long",
        "ui_step_selector_control",
        "ui_step_timeout",
        "ui_step_index",
        "ui_step_type_empty",
        "ui_step_type_too_long",
        "ui_step_interpolated",
    )

    private val table: Map<String, Text> = mapOf(
        // --- Regola ---------------------------------------------------------------------------
        "name_invalid" to t(
            "The rule needs a name of up to 120 characters.",
            "La regola ha bisogno di un nome lungo al massimo 120 caratteri.",
        ),
        "no_actions" to t("The rule has no actions.", "La regola non ha azioni."),
        // 0.8: un tipo (o un campo) che esiste nel modello ma è ancora spento; il dettaglio dice quale.
        "not_available_yet" to t(
            "This is not available in this version.",
            "Non disponibile in questa versione.",
        ),
        // --- 0.8: SMS, chiamate, Intent, filtro chiamate ---
        "sms_number_invalid" to t(
            "The SMS number is not valid: an optional + and 7 to 15 digits, nothing else.",
            "Il numero dell'SMS non è valido: + facoltativo e da 7 a 15 cifre, nient'altro.",
        ),
        "sms_number_template_invalid" to t(
            "The SMS recipient is either a number or only a variable with the number of whoever called or texted.",
            "Il destinatario dell'SMS è un numero oppure solo una variabile col numero di chi ha chiamato o scritto.",
        ),
        "sms_number_not_sender" to t(
            "The SMS recipient variable must be the number of whoever called or texted, as it arrived.",
            "La variabile del destinatario deve essere il numero di chi ha chiamato o scritto, così com'è arrivato.",
        ),
        "sms_text_invalid" to t(
            "The SMS text is empty or longer than 480 characters.",
            "Il testo dell'SMS è vuoto o supera i 480 caratteri.",
        ),
        "sms_cost" to t(
            "Sending SMS may cost money. Argus sends at most 10 SMS an hour, 3 an hour to the same number.",
            "Inviare SMS può costare. Argus ne invia al massimo 10 l'ora, 3 l'ora allo stesso numero.",
        ),
        "sms_to_caller" to t(
            "The SMS goes to whoever called or texted. Caller IDs can be forged: a stranger can make your phone text a number of their choice, even a paid one, up to 3 times an hour.",
            "L'SMS va a chi ha chiamato o scritto. Il numero di chi chiama si può falsificare: un estraneo può far mandare dal tuo telefono SMS a un numero scelto da lui, anche a pagamento, fino a 3 volte l'ora.",
        ),
        "call_number_invalid" to t(
            "The number to call is not valid: a written number with an optional + and 7 to 15 digits, no * # or pauses.",
            "Il numero da chiamare non è valido: un numero scritto, + facoltativo e da 7 a 15 cifre, senza * # o pause.",
        ),
        "call_cost" to t(
            "A phone call may cost money. Argus places at most 3 calls an hour.",
            "Una chiamata può costare. Argus ne fa al massimo 3 l'ora.",
        ),
        "intent_target_missing" to t(
            "The Intent needs an action, or a package and a class together.",
            "L'Intent ha bisogno di un'azione, oppure di pacchetto e classe insieme.",
        ),
        "intent_service_needs_component" to t(
            "Starting a service needs both the package and the class.",
            "Per avviare un servizio servono sia il pacchetto sia la classe.",
        ),
        "intent_name_invalid" to t(
            "The Intent action, package, class or MIME type is not valid or has hidden characters.",
            "Azione, pacchetto, classe o tipo MIME dell'Intent non validi o con caratteri nascosti.",
        ),
        "intent_target_forbidden" to t(
            "An Intent cannot be sent to Argus itself.",
            "Un Intent non può essere rivolto ad Argus stesso.",
        ),
        "intent_action_forbidden" to t(
            "This Intent action is not allowed: it would call, install, uninstall, delete or reset.",
            "Questa azione dell'Intent non è ammessa: chiamerebbe, installerebbe, disinstallerebbe, cancellerebbe o resetterebbe.",
        ),
        "intent_data_invalid" to t(
            "The Intent data must be a written address (URI) with a scheme, without variables.",
            "I dati dell'Intent devono essere un indirizzo (URI) scritto, con uno schema e senza variabili.",
        ),
        "intent_data_scheme_forbidden" to t(
            "The Intent data cannot be a file:, javascript: or intent: address.",
            "I dati dell'Intent non possono essere un indirizzo file:, javascript: o intent:.",
        ),
        "intent_too_many_extras" to t("An Intent has at most 16 extras.", "Un Intent ha al massimo 16 extra."),
        "intent_extra_invalid" to t(
            "An Intent extra has an invalid or repeated name, or an empty value or one that does not match its type.",
            "Un extra dell'Intent ha un nome non valido o ripetuto, oppure un valore vuoto o diverso dal suo tipo.",
        ),
        "intent_extra_external_value" to t(
            "An Intent extra is filled with outside data (a message, a notification or text read from the phone): the other app receives it as it is.",
            "Un extra dell'Intent è riempito con un dato esterno (messaggio, notifica o testo letto dal telefono): l'altra app lo riceve così com'è.",
        ),
        "screen_call_trigger" to t(
            "Call screening needs the \"incoming call\" trigger.",
            "Il filtro chiamate richiede il trigger «chiamata in arrivo».",
        ),
        "screen_call_sim_filter" to t(
            "Call screening does not support the SIM filter.",
            "Il filtro chiamate non ammette il filtro SIM.",
        ),
        "screen_call_nested" to t(
            "Call screening must be one of the main actions, not inside if/while or the end actions.",
            "Il filtro chiamate va tra le azioni principali, non dentro if/while o nelle azioni di fine.",
        ),
        "screen_call_duplicate" to t("A rule can screen calls only once.", "Una regola può filtrare le chiamate una volta sola."),
        "screen_call_confirm_exit" to t(
            "Call screening decides before the phone rings: it cannot ask for confirmation or span an interval.",
            "Il filtro chiamate decide prima dello squillo: non può chiedere conferma né durare un intervallo.",
        ),
        "screen_call_condition_slow" to t(
            "With call screening only time-of-day and day-of-week conditions are allowed: the answer must be immediate.",
            "Con il filtro chiamate sono ammesse solo condizioni di orario e giorno della settimana: la risposta deve essere immediata.",
        ),
        // 0.8: regole-intervallo («finché…, poi rimetti com'era»).
        "exit_start_one_shot" to t(
            "A rule that runs only once cannot have an end: it would switch off right after it starts.",
            "Una regola che scatta una volta sola non può avere una fine: si spegnerebbe subito dopo l'inizio.",
        ),
        "exit_trigger_unsupported" to t(
            "The end cannot be immediate, manual, a single time or a wait in an area.",
            "La fine non può essere immediata, manuale, a un'ora singola o un'attesa in un'area.",
        ),
        "exit_trigger_same_as_start" to t(
            "The end needs a different trigger from the start.",
            "La fine deve avere un trigger diverso dall'inizio.",
        ),
        "exit_geofence_mismatch" to t(
            "Start and end on a place must use the same area: arriving (or staying) at the start, leaving at the end.",
            "Inizio e fine su un luogo devono usare la stessa area: l'arrivo (o la sosta) all'inizio, l'uscita alla fine.",
        ),
        "exit_calendar_same_phase" to t(
            "Start and end on the calendar must be one the start of an event and the other its end.",
            "Inizio e fine sul calendario devono essere uno l'inizio di un evento e l'altra la sua fine.",
        ),
        "exit_sensor_same_kind" to t(
            "Start and end on the sensors must use two different gestures.",
            "Inizio e fine sui sensori devono usare due gesti diversi.",
        ),
        "exit_nfc_resolve_unsupported" to t(
            "The tag that ends the rule must already be known: it cannot be read at activation.",
            "Il tag che chiude la regola deve essere già noto: non si legge all'attivazione.",
        ),
        "exit_app_usage_twice" to t(
            "Start and end cannot both be app usage times.",
            "Inizio e fine non possono essere entrambi tempi d'uso di un'app.",
        ),
        "exit_nothing_to_do" to t(
            "The end neither puts values back nor runs actions: it would do nothing.",
            "La fine non rimette i valori e non ha azioni: non farebbe nulla.",
        ),
        "clipboard_extract_and_regex" to t(
            "The copy has both the code recognition and a pattern: only one of the two is allowed",
            "La copia ha sia il riconoscimento del codice sia un modello: ne è ammesso uno solo",
        ),
        "exit_nothing_to_restore" to t(
            "No start action changes a value that the end can put back.",
            "Nessuna azione d'inizio cambia un valore che la fine possa rimettere.",
        ),
        "exit_ask_unsupported" to t(
            "The end actions cannot ask questions: the end does not wait for answers.",
            "Le azioni di fine non possono fare domande: la fine non aspetta risposte.",
        ),
        "exit_var_trigger_payload_unsupported" to t(
            "A variable reads the start message, which is not there at the end: the end actions could never run.",
            "Una variabile legge il messaggio d'inizio, che alla fine non c'è: le azioni di fine non partirebbero mai.",
        ),
        // 0.8: «chiedimi prima», domande con pulsanti, risposte AI vincolate.
        "confirm_timeout_invalid" to t(
            "The confirmation must wait between 30 seconds and 60 minutes.",
            "La conferma deve aspettare fra 30 secondi e 60 minuti.",
        ),
        "confirm_one_shot_unsupported" to t(
            "A rule that runs only once cannot ask for confirmation: it switches off before you answer.",
            "Una regola che scatta una volta sola non può chiedere conferma: si spegne prima della risposta.",
        ),
        "ask_prompt_invalid" to t(
            "The question is required and can be at most 120 characters, on one line.",
            "La domanda è obbligatoria, al massimo 120 caratteri su una riga.",
        ),
        "ask_choices_invalid" to t(
            "A question needs 2 to 4 different choices of 1 to 24 characters.",
            "Una domanda vuole da 2 a 4 scelte diverse, da 1 a 24 caratteri.",
        ),
        "ask_timeout_invalid" to t(
            "A question can wait from 10 seconds to 60 minutes.",
            "Una domanda può aspettare da 10 secondi a 60 minuti.",
        ),
        "ask_default_invalid" to t(
            "The default answer must be one of the choices.",
            "La risposta predefinita deve essere una delle scelte.",
        ),
        "llm_output_requires_capture" to t(
            "A constrained AI answer must be saved in a variable.",
            "Una risposta AI vincolata va salvata in una variabile.",
        ),
        "llm_output_choices_invalid" to t(
            "The AI answer needs 2 to 8 different labels (a-z, 0-9, _ and -, up to 24 characters).",
            "La risposta AI vuole da 2 a 8 etichette diverse (a-z, 0-9, _ e -, al massimo 24 caratteri).",
        ),
        "llm_output_choices_forbidden" to t(
            "Only a choice answer has labels.",
            "Solo una risposta a scelta ha etichette.",
        ),
        "llm_output_bounds_required" to t(
            "A numeric AI answer needs both a minimum and a maximum.",
            "Una risposta AI numerica vuole sia un minimo sia un massimo.",
        ),
        "llm_output_bounds_invalid" to t(
            "The minimum must not exceed the maximum, within ±10^15.",
            "Il minimo non può superare il massimo, entro ±10^15.",
        ),
        "llm_output_bounds_forbidden" to t(
            "Only a numeric answer has a minimum and a maximum.",
            "Solo una risposta numerica ha un minimo e un massimo.",
        ),
        "cooldown_invalid" to t("The cooldown cannot be negative.", "Il cooldown non può essere negativo."),
        "cooldown_raised" to t(
            "Cooldown below 60 s on an AI rule: Argus will enforce 60 s.",
            "Cooldown sotto i 60 s su una regola con AI: Argus userà 60 s.",
        ),
        "sensor_cooldown_invalid" to t(
            "Sensor triggers need a cooldown between 1 minute and 7 days.",
            "I trigger sensore richiedono un cooldown tra 1 minuto e 7 giorni.",
        ),
        "conditions_too_many" to t(
            "Too many conditions (maximum 64).",
            "Troppe condizioni (massimo 64).",
        ),
        "condition_too_deep" to t(
            "The conditions are nested too deeply.",
            "Le condizioni sono annidate troppo in profondità.",
        ),
        "condition_empty" to t(
            "An AND/OR condition has no members.",
            "Una condizione E/O non ha elementi.",
        ),
        "too_many_actions_total" to t(
            "Too many actions in total (maximum 64).",
            "Troppe azioni in totale (massimo 64).",
        ),
        "flow_too_deep" to t(
            "If/repeat blocks are nested too deeply (maximum 4 levels).",
            "I blocchi se/ripeti sono annidati troppo in profondità (massimo 4 livelli).",
        ),
        "flow_empty_branch" to t(
            "An if or repeat block has no actions to run.",
            "Un blocco se o ripeti non ha azioni da eseguire.",
        ),
        "time_budget_exceeded" to t(
            "The worst-case running time is over 6 hours: reduce repeats, delays or long actions.",
            "Il tempo massimo di esecuzione supera le 6 ore: riduci ripetizioni, attese o azioni lunghe.",
        ),
        "generative_in_loop" to t(
            "An AI call is inside a repeat: it can run on every round, up to 30 AI calls each time the rule runs.",
            "Una chiamata AI è dentro una ripetizione: può partire a ogni giro, fino a 30 chiamate AI a ogni esecuzione della regola.",
        ),

        // --- Trigger --------------------------------------------------------------------------
        "time_spec" to t(
            "A time trigger needs exactly one of: a schedule, a date and time, a delay, or sunrise/sunset.",
            "Un trigger a tempo richiede esattamente uno tra pianificazione, data e ora, ritardo, o alba/tramonto.",
        ),
        "tz_invalid" to t("The time zone is not valid.", "Il fuso orario non è valido."),
        "cron_invalid" to t("The schedule expression is not valid.", "L'espressione di pianificazione non è valida."),
        "cron_never_fires" to t(
            "The schedule never matches a real date (for example 30 February), so the rule would never run.",
            "La pianificazione non corrisponde a nessuna data reale (per esempio il 30 febbraio): la regola non scatterebbe mai.",
        ),
        "at_invalid" to t("The date and time are not valid.", "La data e l'ora non sono valide."),
        "after_ms_invalid" to t(
            "The delay must be between 1 second and 7 days.",
            "Il ritardo deve essere tra 1 secondo e 7 giorni.",
        ),
        "solar_offset_invalid" to t(
            "The shift from sunrise or sunset must be between 12 hours before and 12 hours after.",
            "Lo spostamento da alba o tramonto deve essere tra 12 ore prima e 12 ore dopo.",
        ),
        "solar_location_invalid" to t(
            "The position for sunrise and sunset is not valid: the phone reads it when the rule is activated.",
            "La posizione per alba e tramonto non è valida: la legge il telefono quando la regola viene attivata.",
        ),
        "radius_invalid" to t(
            "The location radius is not valid (up to 100 km).",
            "Il raggio del luogo non è valido (fino a 100 km).",
        ),
        "radius_small" to t(
            "Radius under 100 m: the trigger can arrive minutes late in the background.",
            "Raggio sotto i 100 m: lo scatto in background può arrivare con minuti di ritardo.",
        ),
        "loitering_invalid" to t(
            "Staying in a place must last from 1 to 120 minutes.",
            "La permanenza in un luogo deve durare da 1 a 120 minuti.",
        ),
        "geofence_loitering_unsupported" to t(
            "A waiting time only applies to staying in a place, not to entering or leaving it.",
            "Un'attesa vale solo per la permanenza in un luogo, non per l'ingresso o l'uscita.",
        ),
        // 0.8: trigger fisici.
        "nfc_tag_missing" to t(
            "The NFC tag is missing: it is read when you turn on the rule.",
            "Manca il tag NFC: si legge quando attivi la regola.",
        ),
        "nfc_tag_invalid" to t(
            "The NFC tag id is not valid.",
            "L'identificativo del tag NFC non è valido.",
        ),
        "nfc_scan_unverifiable" to t(
            "Before Android 15 a tag scan cannot be proven to come from the phone: shell commands and screen macros of this rule will never run, the other actions will.",
            "Prima di Android 15 non si può provare che una lettura del tag venga dal telefono: comandi shell e macro sullo schermo di questa regola non partiranno mai, le altre azioni sì.",
        ),
        "nfc_scan_verified_only" to t(
            "Shell commands and screen macros of this rule run only when the phone proves the tag scan came from its NFC service; otherwise only the other actions run.",
            "Comandi shell e macro sullo schermo di questa regola partono solo se il telefono prova che la lettura del tag viene dal suo servizio NFC; altrimenti partono solo le altre azioni.",
        ),
        "nfc_tag_ambiguous" to t(
            "The NFC tag is already set: it cannot also be read again when you turn on the rule.",
            "Il tag NFC è già impostato: non si può anche rileggere quando attivi la regola.",
        ),
        "next_alarm_offset_invalid" to t(
            "The time before the next alarm must be 0 to 180 minutes.",
            "Il tempo prima della prossima sveglia deve essere da 0 a 180 minuti.",
        ),
        "app_usage_minutes_invalid" to t(
            "The time of use must be 1 to 1440 minutes.",
            "Il tempo d'uso deve essere da 1 a 1440 minuti.",
        ),
        "geofence_coords" to t(
            "The coordinates are missing or out of range.",
            "Le coordinate mancano o sono fuori intervallo.",
        ),
        "notification_own_package" to t(
            "Argus notifications cannot trigger Argus rules.",
            "Le notifiche di Argus non possono innescare regole di Argus.",
        ),
        "conversation_id_invalid" to t(
            "The conversation id cannot be empty.",
            "L'id della conversazione non può essere vuoto.",
        ),
        "conversation_id_unresolved" to t(
            "The contact was not recognised: add it to the whitelist and ask again.",
            "Contatto non riconosciuto: aggiungilo alla whitelist e richiedi di nuovo la regola.",
        ),
        "sender_spoofable" to t(
            "Matching by display name can be spoofed: prefer a verified conversation.",
            "Il confronto per nome visualizzato è falsificabile: meglio una conversazione verificata.",
        ),
        "sender_invalid" to t("The sender filter is empty or too long.", "Il filtro mittente è vuoto o troppo lungo."),
        "title_match_invalid" to t("The title filter is empty or too long.", "Il filtro titolo è vuoto o troppo lungo."),
        "text_match_invalid" to t("The text filter is empty or too long.", "Il filtro testo è vuoto o troppo lungo."),
        "sms_text_match_invalid" to t(
            "The SMS text filter is invalid or used on a trigger that is not an incoming SMS.",
            "Il filtro sul testo dell'SMS non è valido o è usato su un trigger che non è un SMS in arrivo.",
        ),
        "number_invalid" to t("The number filter is empty or too long.", "Il filtro numero è vuoto o troppo lungo."),
        "match_invalid" to t("The device filter is empty or too long.", "Il filtro dispositivo è vuoto o troppo lungo."),
        "sim_invalid" to t(
            "The SIM filter must be SIM 1 or SIM 2.",
            "Il filtro SIM deve essere SIM 1 o SIM 2.",
        ),
        "battery_spec" to t(
            "A battery trigger needs exactly one threshold: below or above.",
            "Un trigger batteria richiede esattamente una soglia: sotto oppure sopra.",
        ),
        "battery_threshold_invalid" to t(
            "The battery threshold must be between 1% and 99%.",
            "La soglia della batteria deve essere tra 1% e 99%.",
        ),
        "mode_to_invalid" to t(
            "The mode is not valid: Do Not Disturb is off, priority or total; the ringer is normal, vibrate or silent.",
            "La modalità non è valida: Non disturbare è off, priority o total; la suoneria è normal, vibrate o silent.",
        ),
        "pkg_blank" to t("The app package is missing.", "Il package dell'app manca."),
        "package_invalid" to t("The app package name is not valid.", "Il nome del package dell'app non è valido."),
        "sensor_event_count_invalid" to t(
            "The event count is not valid for this sensor.",
            "Il conteggio degli eventi non è valido per questo sensore.",
        ),
        "sensor_sampling_unsupported" to t(
            "Continuous or high-rate sensor sampling is not available.",
            "Il campionamento continuo o ad alta frequenza del sensore non è disponibile.",
        ),

        // --- Condizioni -----------------------------------------------------------------------
        "time_window_invalid" to t(
            "The time window is not valid: use HH:mm and a time zone.",
            "La finestra oraria non è valida: usa HH:mm e un fuso orario.",
        ),
        // 0.8: condizioni di contesto e trigger del calendario.
        "weekday_invalid" to t(
            "The days condition needs at least one day and a valid time zone.",
            "La condizione sui giorni ha bisogno di almeno un giorno e di un fuso orario valido.",
        ),
        "wifi_ssid_invalid" to t(
            "Write the Wi-Fi network name (up to 32 characters).",
            "Scrivi il nome della rete Wi-Fi (al massimo 32 caratteri).",
        ),
        "bluetooth_device_invalid" to t(
            "Write the Bluetooth device name or address.",
            "Scrivi il nome o l'indirizzo del dispositivo Bluetooth.",
        ),
        "calendar_filter_invalid" to t(
            "Write the event title or the calendar name, or leave the filter out.",
            "Scrivi il titolo dell'evento o il nome del calendario, oppure togli il filtro.",
        ),
        "calendar_offset_invalid" to t(
            "The calendar offset must be between -120 and 120 minutes.",
            "Lo spostamento rispetto all'evento deve essere tra -120 e 120 minuti.",
        ),
        "state_key_unknown" to t(
            "The device state used in a condition is not known.",
            "Lo stato del dispositivo usato in una condizione non è noto.",
        ),
        "state_value_invalid" to t(
            "The value or operator is not valid for this device state.",
            "Il valore o l'operatore non è valido per questo stato del dispositivo.",
        ),
        "state_query_policy_incompatible" to t(
            "The state reader policy version is not compatible.",
            "La versione della policy del lettore di stato non è compatibile.",
        ),
        "state_query_invalid" to t(
            "The state reader or its parameters are not valid.",
            "Il lettore di stato o i suoi parametri non sono validi.",
        ),
        "state_compare_invalid" to t(
            "The type, operator or expected value do not fit the state reader.",
            "Tipo, operatore o valore atteso non sono adatti al lettore di stato.",
        ),
        "location_invalid" to t(
            "The condition coordinates are out of range.",
            "Le coordinate della condizione sono fuori intervallo.",
        ),
        "var_compare_outside_flow" to t(
            "Comparing variables is only allowed inside if or repeat blocks.",
            "Il confronto tra variabili è ammesso solo dentro i blocchi se o ripeti.",
        ),
        "var_compare_undeclared" to t(
            "A comparison uses a variable that was not declared.",
            "Un confronto usa una variabile che non è stata dichiarata.",
        ),
        "var_not_definitely_assigned" to t(
            "A variable may be used before it has a value on every path.",
            "Una variabile può essere usata prima di avere un valore su ogni percorso.",
        ),
        "var_compare_rhs_invalid" to t(
            "A comparison needs exactly one value to compare against (or none for even/odd).",
            "Un confronto richiede esattamente un valore di confronto (nessuno per pari/dispari).",
        ),
        "var_compare_type_invalid" to t(
            "The comparison operator or value does not fit the variable type.",
            "L'operatore o il valore del confronto non è adatto al tipo della variabile.",
        ),
        "var_compare_invalid" to t(
            "The comparison value is too long or contains control characters.",
            "Il valore di confronto è troppo lungo o contiene caratteri di controllo.",
        ),

        // --- Variabili, capture, interpolazione ----------------------------------------------
        "too_many_vars" to t(
            "Too many variables (maximum 16, captured outputs included).",
            "Troppe variabili (massimo 16, comprese le uscite catturate).",
        ),
        "var_name_invalid" to t(
            "A variable name is not valid: use lowercase letters, digits and underscores.",
            "Il nome di una variabile non è valido: usa minuscole, cifre e trattini bassi.",
        ),
        "var_name_duplicate" to t("Two variables have the same name.", "Due variabili hanno lo stesso nome."),
        "var_state_query_invalid" to t(
            "A variable reads a state reader that is not valid.",
            "Una variabile legge un lettore di stato non valido.",
        ),
        "var_state_policy_incompatible" to t(
            "A variable uses an incompatible state reader policy.",
            "Una variabile usa una policy del lettore di stato non compatibile.",
        ),
        "var_state_type_invalid" to t(
            "A variable declares a type its state reader cannot return.",
            "Una variabile dichiara un tipo che il suo lettore di stato non può restituire.",
        ),
        "var_state_underclassified" to t(
            "A state reader variable is classified below its minimum privacy level.",
            "Una variabile da lettore di stato è classificata sotto il livello minimo di riservatezza.",
        ),
        "var_random_max_invalid" to t(
            "The random number limit must be between 1 and 1,000,000.",
            "Il limite del numero casuale deve essere tra 1 e 1.000.000.",
        ),
        "var_clock_tz_invalid" to t(
            "A clock variable uses a time zone that does not exist: use an IANA name such as Europe/Rome, or leave it empty for the phone's time zone.",
            "Una variabile orologio usa un fuso orario che non esiste: usa un nome IANA come Europe/Rome, oppure lascialo vuoto per il fuso del telefono.",
        ),
        "var_clock_pattern_invalid" to t(
            "A clock variable has a time format that is not valid or longer than 40 characters (for example HH:mm or EEEE d MMMM).",
            "Una variabile orologio ha un formato dell'ora non valido o più lungo di 40 caratteri (per esempio HH:mm o EEEE d MMMM).",
        ),
        "var_literal_invalid" to t(
            "A fixed value is too long, contains control characters, or was removed when the rule was shared: write it again.",
            "Un valore fisso è troppo lungo, contiene caratteri di controllo oppure è stato tolto quando la regola è stata condivisa: riscrivilo.",
        ),
        "var_literal_type_invalid" to t(
            "A fixed value does not match its declared type.",
            "Un valore fisso non corrisponde al tipo dichiarato.",
        ),
        "var_trigger_payload_unsupported" to t(
            "A variable reads the trigger payload, but this trigger has none.",
            "Una variabile legge il contenuto del trigger, ma questo trigger non ne ha.",
        ),
        "var_trigger_field_unsupported" to t(
            "A variable reads a trigger field that does not exist for this trigger.",
            "Una variabile legge un campo del trigger che non esiste per questo trigger.",
        ),
        "var_trigger_underclassified" to t(
            "External data must be classified at least private.",
            "I dati esterni devono essere classificati almeno come privati.",
        ),
        "var_extraction_regex_invalid" to t(
            "A variable extraction pattern is empty, unsafe or incompatible.",
            "Il modello di estrazione di una variabile è vuoto, non sicuro o incompatibile.",
        ),
        "capture_name_invalid" to t(
            "A captured output name is not valid.",
            "Il nome di un'uscita catturata non è valido.",
        ),
        "capture_name_duplicate" to t(
            "A captured output name is already used by another capture or variable.",
            "Il nome di un'uscita catturata è già usato da un'altra cattura o variabile.",
        ),
        "p4_invoke_llm_v2_unsupported" to t(
            "The shared-state AI action is not allowed in programs with variables or flow control yet.",
            "L'azione AI con stato condiviso non è ancora ammessa in programmi con variabili o blocchi di flusso.",
        ),
        "interpolation_malformed" to t(
            "A \${variable} reference in a text field is malformed.",
            "Un riferimento \${variabile} in un campo di testo è malformato.",
        ),
        "interpolation_undeclared_var" to t(
            "A text field uses a variable that was not declared.",
            "Un campo di testo usa una variabile che non è stata dichiarata.",
        ),
        "interpolation_tainted_authority" to t(
            "External data is not allowed in this command or target field.",
            "I dati esterni non sono ammessi in questo campo di comando o destinazione.",
        ),
        "interpolation_shell_context" to t(
            "External data sits where a shell command cannot quote it safely (command substitution, backticks, here-document, comment, a variable name, or a number with other text attached): the action would be blocked when it runs.",
            "Un dato esterno è in un punto del comando shell dove non si può quotare in sicurezza (sostituzione di comando, backtick, here-document, commento, nome di variabile o numero con altro testo attaccato): l'azione verrebbe bloccata all'esecuzione.",
        ),
        "interpolation_shell_command_position" to t(
            "External data is in the command name position: it would choose which program runs. Write the command name literally.",
            "Un dato esterno è al posto del nome del comando: sceglierebbe quale programma parte. Scrivi il nome del comando per esteso.",
        ),
        "interpolation_shell_reevaluated" to t(
            "External data goes to a command that reads it again as code (sh -c, eval, su, xargs, awk, sed, find -exec…): quotes cannot protect it, so the action could never run.",
            "Un dato esterno va a un comando che lo rilegge come codice (sh -c, eval, su, xargs, awk, sed, find -exec…): gli apici non lo proteggono, quindi l'azione non potrebbe mai partire.",
        ),
        "interpolation_shell_numeric" to t(
            "External data is used where the shell computes a number: when the rule runs it must be a whole number, otherwise the action is blocked.",
            "Un dato esterno è usato dove la shell calcola un numero: quando la regola gira deve essere un numero intero, altrimenti l'azione si blocca.",
        ),
        "interpolation_shell_option" to t(
            "External data starts a command argument with no \"--\" before it: a value starting with \"-\" would be read as an option.",
            "Un dato esterno apre un argomento del comando senza \"--\" prima: un valore che inizia con \"-\" verrebbe letto come un'opzione.",
        ),
        "secret_interpolation_disclosure" to t(
            "A secret variable will be sent to the configured AI service.",
            "Una variabile segreta verrà inviata al servizio AI configurato.",
        ),
        "while_iterations_ambiguous" to t(
            "A repeat block needs exactly one of: a fixed count or a count variable.",
            "Un blocco ripeti richiede esattamente uno tra conteggio fisso e variabile di conteggio.",
        ),
        "while_iterations_var_undeclared" to t(
            "The repeat count variable was not declared.",
            "La variabile del conteggio di ripetizioni non è stata dichiarata.",
        ),
        "while_iterations_var_type_invalid" to t(
            "The repeat count variable must be a number.",
            "La variabile del conteggio di ripetizioni deve essere un numero.",
        ),
        "while_iterations_invalid" to t(
            "The repeat count must be between 1 and 1000.",
            "Il conteggio di ripetizioni deve essere tra 1 e 1000.",
        ),
        "while_delay_invalid" to t(
            "The delay between repeats must be between 0 and 1 hour.",
            "L'attesa tra le ripetizioni deve essere tra 0 e 1 ora.",
        ),

        // --- Azioni ---------------------------------------------------------------------------
        "ringer_mode_invalid" to t("The ringer mode is not valid.", "La modalità suoneria non è valida."),
        "url_invalid" to t(
            "The URL is not valid or its scheme is not allowed.",
            "L'URL non è valido o lo schema non è consentito.",
        ),
        "url_userinfo" to t(
            "The URL has a name or credentials before \"@\": the address would open a different site than the one it seems to show.",
            "L'URL ha un nome o delle credenziali prima di \"@\": l'indirizzo aprirebbe un sito diverso da quello che sembra.",
        ),
        "title_invalid" to t("The title is missing or too long.", "Il titolo manca o è troppo lungo."),
        "text_invalid" to t("The text is missing or too long.", "Il testo manca o è troppo lungo."),
        "coordinates_invalid" to t("The tap coordinates are out of range.", "Le coordinate del tocco sono fuori intervallo."),
        "goal_invalid" to t("The AI goal is missing or too long.", "L'obiettivo dell'AI manca o è troppo lungo."),
        "shell_invalid" to t(
            "The shell command is missing, too long or contains an unrunnable character.",
            "Il comando shell manca, è troppo lungo o contiene un carattere non eseguibile.",
        ),
        "shell_external_trigger" to t(
            "Shell commands only run from time, location, connectivity or sensor triggers, or from a whitelisted one-to-one WhatsApp chat. SMS and calls are excluded because the sender can be forged.",
            "I comandi shell partono solo da trigger a tempo, luogo, connettività o sensore, oppure da una chat WhatsApp 1:1 in whitelist. SMS e chiamate sono esclusi perché il mittente è falsificabile.",
        ),
        "shell_review" to t(
            "The shell command runs exactly as approved, with a 30 s limit.",
            "Il comando shell viene eseguito esattamente come approvato, con limite di 30 s.",
        ),
        "shell_contact_trigger" to t(
            "The whitelisted contact can start this command whenever the message matches; the command stays the approved one, the timing is theirs.",
            "Il contatto in whitelist potrà avviare questo comando ogni volta che il messaggio corrisponde: il comando resta quello approvato, il momento lo sceglie lui.",
        ),
        "clipboard_source_missing" to t(
            "Copying to the clipboard needs a trigger with text (an SMS or a notification).",
            "Copiare negli appunti richiede un trigger con testo (un SMS o una notifica).",
        ),
        "extraction_regex_invalid" to t(
            "The extraction pattern is unsafe, incompatible or too long.",
            "Il modello di estrazione non è sicuro, è incompatibile o è troppo lungo.",
        ),
        "alarm_time_invalid" to t("The alarm time is out of range.", "L'ora della sveglia è fuori intervallo."),
        "alarm_label_invalid" to t("The alarm label is empty or too long.", "L'etichetta della sveglia è vuota o troppo lunga."),
        "timer_seconds_invalid" to t(
            "The timer length must be between 1 second and 24 hours.",
            "La durata del timer deve essere tra 1 secondo e 24 ore.",
        ),
        "timer_label_invalid" to t("The timer label is empty or too long.", "L'etichetta del timer è vuota o troppo lunga."),
        "volume_level_invalid" to t("The volume level must be between 0 and 100.", "Il livello del volume deve essere tra 0 e 100."),
        "settings_pkg_missing" to t(
            "The app details screen needs an app package.",
            "La schermata dettagli app richiede un package.",
        ),
        "settings_pkg_invalid" to t("The app package for the settings screen is not valid.", "Il package per la schermata impostazioni non è valido."),
        "settings_pkg_unexpected" to t(
            "A package is only allowed for the app details screen.",
            "Il package è ammesso solo per la schermata dettagli app.",
        ),
        "vibrate_duration_invalid" to t(
            "The vibration length must be between 1 and 10,000 ms.",
            "La durata della vibrazione deve essere tra 1 e 10.000 ms.",
        ),
        "wait_duration_invalid" to t(
            "The pause length must be between 1 ms and 1 hour.",
            "La durata della pausa deve essere tra 1 ms e 1 ora.",
        ),
        "write_setting_key_invalid" to t(
            "The setting name is not valid (shape or length).",
            "Il nome dell'impostazione non è valido (forma o lunghezza).",
        ),
        "write_setting_key_interpolated" to t(
            "The setting name must be written literally, without variables.",
            "Il nome dell'impostazione va scritto per esteso, senza variabili.",
        ),
        "write_setting_value_invalid" to t(
            "The setting value is empty, too long or contains control characters.",
            "Il valore dell'impostazione è vuoto, troppo lungo o contiene caratteri di controllo.",
        ),
        "write_setting_review" to t(
            "The setting is written exactly as shown in the rule: check the namespace, name and value.",
            "L'impostazione viene scritta esattamente come mostrato nella regola: controlla namespace, nome e valore.",
        ),
        "write_setting_high_impact" to t(
            "This rule changes a phone security setting (debugging, accessibility, keyboard, app verification, notification access, autofill, assistant, proxy or DNS). Only arm it if you know what it does.",
            "Questa regola cambia un'impostazione di sicurezza del telefono (debug, accessibilità, tastiera, verifica delle app, accesso alle notifiche, compilazione automatica, assistente, proxy o DNS). Armala solo se sai cosa fa.",
        ),
        "write_setting_external_value" to t(
            "The value written comes from external data (a message, a notification or text read from the phone).",
            "Il valore scritto arriva da un dato esterno (messaggio, notifica o testo letto dal telefono).",
        ),
        "invisible_characters" to t(
            "The command, address or setting contains invisible or text-direction characters: what you see may not be what runs.",
            "Il comando, l'indirizzo o l'impostazione contiene caratteri invisibili o che cambiano la direzione del testo: quello che vedi può non essere quello che viene eseguito.",
        ),

        // --- Azioni generative ----------------------------------------------------------------
        "state_context_empty" to t(
            "The shared-state AI action needs at least one explicit state reader.",
            "L'azione AI con stato condiviso richiede almeno un lettore di stato esplicito.",
        ),
        "state_context_too_large" to t(
            "Too many state readers in the AI action (maximum 16).",
            "Troppi lettori di stato nell'azione AI (massimo 16).",
        ),
        "state_context_duplicated" to t(
            "The same state reader is listed twice in the AI action.",
            "Lo stesso lettore di stato è elencato due volte nell'azione AI.",
        ),
        "state_context_policy_incompatible" to t(
            "A state reader in the AI action has an incompatible policy version.",
            "Un lettore di stato nell'azione AI ha una versione di policy non compatibile.",
        ),
        "state_context_query_invalid" to t(
            "A state reader in the AI action is not valid.",
            "Un lettore di stato nell'azione AI non è valido.",
        ),
        "state_context_type_invalid" to t(
            "A state reader in the AI action declares a type it cannot return.",
            "Un lettore di stato nell'azione AI dichiara un tipo che non può restituire.",
        ),
        "state_context_integrity_invalid" to t(
            "An approved local state reader must be marked trusted.",
            "Un lettore di stato locale approvato deve essere marcato come attendibile.",
        ),
        "state_context_underclassified" to t(
            "A state reader in the AI action is classified below its minimum privacy level.",
            "Un lettore di stato nell'azione AI è classificato sotto il livello minimo di riservatezza.",
        ),
        "state_context_disclosure" to t(
            "The listed state readers will be sent to the configured AI service.",
            "I lettori di stato elencati verranno inviati al servizio AI configurato.",
        ),
        "secret_state_context" to t(
            "This rule shares secret device state with the configured AI service.",
            "Questa regola condivide stato segreto del dispositivo con il servizio AI configurato.",
        ),
        "allowed_tools_unsupported" to t(
            "The allowed tools must include the WhatsApp reply and at most web search.",
            "Gli strumenti consentiti devono includere la risposta WhatsApp e al più la ricerca web.",
        ),
        "no_tools" to t("The AI action has no allowed tools.", "L'azione AI non ha strumenti consentiti."),
        "too_many_tools" to t("Too many tools in the AI action.", "Troppi strumenti nell'azione AI."),
        "timeout_invalid" to t(
            "The AI action timeout is out of range (1 to 120 seconds).",
            "Il timeout dell'azione AI è fuori intervallo (da 1 a 120 secondi).",
        ),
        "tool_invalid" to t("A tool name is not valid.", "Il nome di uno strumento non è valido."),
        "tool_forbidden" to t(
            "A tool is forbidden in AI actions at run time.",
            "Uno strumento è vietato nelle azioni AI all'esecuzione.",
        ),
        "tool_unknown" to t("A tool is not in the catalog.", "Uno strumento non è nel catalogo."),
        "reply_target_unbound" to t(
            "A reply tool must be bound to the sender of the trigger.",
            "Uno strumento di risposta deve essere vincolato al mittente del trigger.",
        ),
        "reply_target_without_tool" to t(
            "The reply is bound to the sender, but no reply tool is allowed.",
            "La risposta è vincolata al mittente, ma nessuno strumento di risposta è consentito.",
        ),
        "context_sources_invalid" to t(
            "The context sources are not valid or are too many.",
            "Le fonti di contesto non sono valide o sono troppe.",
        ),
        "context_sources_empty" to t(
            "The AI action needs at least the notification context source.",
            "L'azione AI richiede almeno la fonte di contesto delle notifiche.",
        ),
        "context_notification_required" to t(
            "The AI context must include the notification.",
            "Il contesto dell'AI deve includere la notifica.",
        ),
        "context_sources_duplicated" to t(
            "The same context source is listed twice.",
            "La stessa fonte di contesto è elencata due volte.",
        ),
        "context_source_unsupported" to t(
            "A context source is not supported by this kind of AI action.",
            "Una fonte di contesto non è supportata da questo tipo di azione AI.",
        ),
        "read_plus_reply" to t(
            "Read tools plus an outgoing channel can leak data.",
            "Strumenti di lettura più un canale in uscita possono esfiltrare dati.",
        ),
        "capture_required" to t(
            "An AI action that only captures a value needs a capture name.",
            "Un'azione AI che cattura solo un valore richiede un nome di cattura.",
        ),
        "reply_target_forbidden" to t(
            "This kind of AI action cannot bind a reply recipient.",
            "Questo tipo di azione AI non può vincolare un destinatario di risposta.",
        ),
        "notification_title_forbidden" to t(
            "This kind of AI action does not use a notification title.",
            "Questo tipo di azione AI non usa un titolo di notifica.",
        ),
        "notification_title_invalid" to t(
            "The notification title is missing, too long or contains control characters.",
            "Il titolo della notifica manca, è troppo lungo o contiene caratteri di controllo.",
        ),
        "reply_target_no_notification" to t(
            "A reply needs a notification trigger.",
            "Una risposta richiede un trigger di notifica.",
        ),
        "reply_wrong_package" to t(
            "This reply does not work with the app of the trigger: WhatsApp uses the WhatsApp reply; Telegram, Signal and Google Messages use the notification reply.",
            "Questa risposta non vale per l'app del trigger: WhatsApp usa la risposta WhatsApp; Telegram, Signal e Google Messaggi la risposta alla notifica.",
        ),
        // 0.8: risposte su Telegram, Signal e Google Messaggi.
        "reply_app_unsupported" to t(
            "Automatic replies are not available for this app: its notifications do not identify the chat reliably.",
            "Le risposte automatiche non sono disponibili per questa app: le sue notifiche non identificano la chat in modo affidabile.",
        ),
        "reply_conversation_unstable" to t(
            "Pick the chat from the whitelist: outside WhatsApp only a chat the app itself identifies can receive replies.",
            "Scegli la chat dalla whitelist: fuori da WhatsApp solo una chat che l'app stessa identifica può ricevere risposte.",
        ),
        "reply_target_group" to t(
            "Automatic replies are only allowed in verified one-to-one chats.",
            "Le risposte automatiche sono ammesse solo in chat 1:1 verificate.",
        ),
        "reply_needs_conversation_id" to t(
            "Automatic replies need a conversation id.",
            "Le risposte automatiche richiedono un id di conversazione.",
        ),
        "target_not_whitelisted" to t(
            "The conversation is not in the whitelist.",
            "La conversazione non è in whitelist.",
        ),
        // 0.8: azioni sulla notifica che ha avviato la regola.
        "notification_action_no_notification" to t(
            "Acting on a notification needs a notification trigger.",
            "Per agire su una notifica serve un trigger di notifica.",
        ),
        "notification_action_label_invalid" to t(
            "Pressing a button needs its visible text (one line, up to 100 characters); dismiss and snooze have none.",
            "Per premere un pulsante serve il suo testo visibile (una riga, al massimo 100 caratteri); chiudi e posticipa non ne hanno.",
        ),
        "notification_action_label_interpolated" to t(
            "The button text must be written out, without variables.",
            "Il testo del pulsante va scritto per intero, senza variabili.",
        ),
        "notification_action_snooze_invalid" to t(
            "Snooze needs a duration from 1 to 1440 minutes; the other operations have none.",
            "Posticipa richiede una durata da 1 a 1440 minuti; le altre operazioni non ne hanno.",
        ),
        "notification_action_forbidden_app" to t(
            "Argus never presses buttons on notifications of this app (system, permissions, store or Argus).",
            "Argus non preme mai pulsanti nelle notifiche di questa app (sistema, permessi, store o Argus).",
        ),
        "notification_click_review" to t(
            "Argus will press this button for you, in the app of the trigger, every time the rule fires.",
            "Argus premerà questo pulsante al posto tuo, nell'app del trigger, ogni volta che la regola scatta.",
        ),

        // --- Approvazione e arm ---------------------------------------------------------------
        "approval_integrity_failure" to t(
            "The draft failed its integrity check.",
            "La bozza non ha superato il controllo di integrità.",
        ),
        "approval_policy_unavailable" to t(
            "The device policy is not available right now.",
            "La policy del dispositivo non è disponibile in questo momento.",
        ),
        "capability_policy_unavailable" to t(
            "The device capabilities could not be checked.",
            "Non è stato possibile verificare le capacità del dispositivo.",
        ),
        // 0.7.0: controllo fatto sul telefono all'approvazione; solo avviso, la regola resta armabile.
        "app_not_installed" to t(
            "An app this rule uses is not installed on this phone: install it, or change the app.",
            "Un'app usata da questa regola non è installata su questo telefono: installala oppure cambia app.",
        ),
        "capability_unavailable" to t(
            "This rule needs a capability the device does not have right now.",
            "Questa regola richiede una capacità che il dispositivo non ha al momento.",
        ),
        "capability_temporarily_unavailable" to t(
            "A capability this rule needs is temporarily unavailable.",
            "Una capacità richiesta da questa regola è temporaneamente non disponibile.",
        ),
        "state_query_unavailable" to t(
            "A state reader used by this rule is not available on this device.",
            "Un lettore di stato usato da questa regola non è disponibile su questo dispositivo.",
        ),
        "state_query_type_mismatch" to t(
            "A state reader does not return the declared type.",
            "Un lettore di stato non restituisce il tipo dichiarato.",
        ),
        "draft_review_unavailable" to t(
            "This revision could not be verified. Reopen the details and try again.",
            "Non è stato possibile verificare questa revisione. Riapri il dettaglio e riprova.",
        ),
        "privacy_generative" to t(
            "This rule sends data to the configured AI service.",
            "Questa regola invia dati al servizio AI configurato.",
        ),
        "schema_or_integrity_review" to t(
            "The rule can no longer be verified and must be recreated.",
            "La regola non è più verificabile e deve essere ricreata.",
        ),

        // --- Conflitti tra regole (un codice per impostazione) -----------------------------
        "conflict_wifi" to t(
            "Another active rule sets Wi-Fi to the opposite value on triggers that may overlap.",
            "Un'altra regola attiva imposta il Wi-Fi sul valore opposto con trigger che possono sovrapporsi.",
        ),
        "conflict_bluetooth" to t(
            "Another active rule sets Bluetooth to the opposite value on triggers that may overlap.",
            "Un'altra regola attiva imposta il Bluetooth sul valore opposto con trigger che possono sovrapporsi.",
        ),
        "conflict_mobile_data" to t(
            "Another active rule sets mobile data to the opposite value on triggers that may overlap.",
            "Un'altra regola attiva imposta i dati mobili sul valore opposto con trigger che possono sovrapporsi.",
        ),
        "conflict_dnd" to t(
            "Another active rule sets Do Not Disturb to a different mode on triggers that may overlap.",
            "Un'altra regola attiva imposta Non disturbare su una modalità diversa con trigger che possono sovrapporsi.",
        ),
        "conflict_ringer" to t(
            "Another active rule sets the ringer to a different mode on triggers that may overlap.",
            "Un'altra regola attiva imposta la suoneria su una modalità diversa con trigger che possono sovrapporsi.",
        ),
        "conflict_dark_mode" to t(
            "Another active rule sets dark mode to a different value on triggers that may overlap.",
            "Un'altra regola attiva imposta la modalità scura su un valore diverso con trigger che possono sovrapporsi.",
        ),
        "conflict_user_mode" to t(
            "Another active rule sets the user mode to a different value on triggers that may overlap.",
            "Un'altra regola attiva imposta la modalità utente su un valore diverso con trigger che possono sovrapporsi.",
        ),
        // --- 0.8 · valori conservati e modalità ---
        "stored_key_invalid" to t(
            "A saved variable name uses lowercase letters, digits and _, starts with a letter, at most 32 characters.",
            "Il nome di una variabile salvata usa lettere minuscole, cifre e _, inizia con una lettera, al massimo 32 caratteri.",
        ),
        "set_stored_invalid" to t(
            "Saving a variable needs a value of at most 1024 characters to set, at most a whole number to add, and nothing to toggle or delete.",
            "Salvare una variabile richiede un valore di al massimo 1024 caratteri da impostare, al più un numero intero da aggiungere e nessun valore per invertire o cancellare.",
        ),
        "stored_compare_invalid" to t(
            "The comparison on a saved variable does not fit its type.",
            "Il confronto su una variabile salvata non è adatto al suo tipo.",
        ),
        // 0.8: intent di altre app.
        "intent_action_invalid" to t(
            "The intent action is not valid: 1 to 200 characters among letters, digits, underscore and dots, with at least one dot.",
            "L'azione dell'intent non è valida: da 1 a 200 caratteri tra lettere, cifre, trattino basso e punti, con almeno un punto.",
        ),
        "intent_action_system" to t(
            "System actions (android.*, com.android.*) have their own triggers: here use the intent that another app sends.",
            "Le azioni di sistema (android.*, com.android.*) hanno già i loro trigger: qui serve l'intent che invia un'altra app.",
        ),
        "intent_extra_key_invalid" to t(
            "The extra name is not valid: 1 to 100 characters among letters, digits, underscore and dots.",
            "Il nome dell'extra non è valido: da 1 a 100 caratteri tra lettere, cifre, trattino basso e punti.",
        ),
        "intent_extra_match_invalid" to t(
            "The text filter of an intent needs the name of the extra it reads, and must not be empty or too long.",
            "Il filtro sul testo di un intent richiede il nome dell'extra che legge e non può essere vuoto o troppo lungo.",
        ),
        "user_mode_name_invalid" to t(
            "A mode name is written as is, 1 to 24 characters.",
            "Il nome di una modalità è scritto per intero, da 1 a 24 caratteri.",
        ),
        "user_mode_unknown" to t(
            "This rule uses a mode that does not exist: add it in System › Modes, or change the rule.",
            "Questa regola usa una modalità che non esiste: aggiungila in Sistema › Modalità oppure cambia la regola.",
        ),
        "user_mode_unavailable" to t(
            "The list of modes could not be read.",
            "Non è stato possibile leggere l'elenco delle modalità.",
        ),

        // --- 0.4.1 · azioni senza Shizuku e richiesta HTTP --------------------------------------
        "speak_text_invalid" to t(
            "The text to read aloud is required and can have up to 1,000 characters.",
            "Il testo da leggere ad alta voce è obbligatorio e lungo al massimo 1.000 caratteri.",
        ),
        "brightness_spec" to t(
            "Brightness needs exactly one of: a level or automatic.",
            "La luminosità richiede esattamente uno tra livello e automatica.",
        ),
        "brightness_level_invalid" to t(
            "The brightness level must be between 0 and 100.",
            "Il livello di luminosità deve essere tra 0 e 100.",
        ),
        "http_url_invalid" to t(
            "The request address must start with https:// (http:// only towards this phone or your own network) and cannot contain a user name or password.",
            "L'indirizzo della richiesta deve iniziare con https:// (http:// solo verso questo telefono o la tua rete) e non può contenere nome utente o password.",
        ),
        "http_url_interpolated" to t(
            "The request address is fixed: it cannot contain a \${variable}.",
            "L'indirizzo della richiesta è fisso: non può contenere una \${variabile}.",
        ),
        "http_headers_too_many" to t(
            "A request can have at most 10 headers.",
            "Una richiesta può avere al massimo 10 intestazioni.",
        ),
        "http_header_interpolated" to t(
            "Headers are fixed: they cannot contain a \${variable}.",
            "Le intestazioni sono fisse: non possono contenere una \${variabile}.",
        ),
        "http_header_invalid" to t(
            "A header is not valid: check its name and value (not empty, no line breaks, no duplicates; Host, Content-Length, Transfer-Encoding and Connection are not allowed).",
            "Un'intestazione non è valida: controlla nome e valore (non vuoto, senza a capo, senza duplicati; Host, Content-Length, Transfer-Encoding e Connection non sono ammessi).",
        ),
        "http_header_not_ascii" to t(
            "A header value can only use plain ASCII characters: no accented letters, curly quotes or emoji. The request would fail every time.",
            "Il valore di un'intestazione può usare solo caratteri ASCII semplici: niente lettere accentate, virgolette tipografiche o emoji. La richiesta fallirebbe ogni volta.",
        ),
        "http_content_type_invalid" to t(
            "The content type is not valid or differs from the Content-Type header.",
            "Il content type non è valido o è diverso dall'intestazione Content-Type.",
        ),
        "http_body_not_allowed" to t(
            "A GET request cannot have a body.",
            "Una richiesta GET non può avere un body.",
        ),
        "http_body_too_large" to t(
            "The body is larger than 16 KB.",
            "Il body supera i 16 KB.",
        ),
        "http_body_secret_disclosure" to t(
            "A secret variable will be sent to the address of the HTTP request.",
            "Una variabile segreta verrà inviata all'indirizzo della richiesta HTTP.",
        ),
        "interpolation_json_context" to t(
            "External data sits in the JSON body outside a quoted string: the action would be blocked when it runs.",
            "Un dato esterno è nel body JSON fuori da una stringa tra virgolette: l'azione verrebbe bloccata all'esecuzione.",
        ),
        // --- 0.8 · risposta catturata, segreti della cassaforte, http sulla rete locale ---------------
        "http_cleartext_local" to t(
            "The request travels unencrypted on your network.",
            "La richiesta viaggia senza cifratura sulla tua rete.",
        ),
        "http_cleartext_secret" to t(
            "A secret never travels unencrypted: on your network the request needs https:// (http:// only towards this phone).",
            "Un segreto non viaggia mai senza cifratura: sulla tua rete la richiesta deve usare https:// (http:// solo verso questo telefono).",
        ),
        "http_extract_without_capture" to t(
            "The part of the response to take only makes sense when the response is kept in a variable.",
            "La parte della risposta da prendere ha senso solo se la risposta viene conservata in una variabile.",
        ),
        "http_extract_invalid" to t(
            "The JSON pointer is not valid: it starts with / (for example /current/temp) and is written out in full.",
            "Il puntatore JSON non è valido: inizia con / (per esempio /current/temp) ed è scritto per intero.",
        ),
        "http_secrets_too_many" to t(
            "At most 10 headers in all, secret ones included, and 10 secret query parameters.",
            "Al massimo 10 intestazioni in tutto, segrete comprese, e 10 parametri di query segreti.",
        ),
        "secret_name_invalid" to t(
            "A secret's name has lowercase letters, digits and _ only, starts with a letter and is at most 32 characters.",
            "Il nome di un segreto ha solo lettere minuscole, cifre e _, inizia con una lettera ed è lungo al massimo 32 caratteri.",
        ),
        "http_secret_ref_invalid" to t(
            "A secret header or query parameter is not valid (name, repeated, Content-Type, or a prefix that is too long or has a \${variable}).",
            "Un'intestazione o un parametro segreto non è valido (nome, ripetuto, Content-Type, o un prefisso troppo lungo o con una \${variabile}).",
        ),
        "http_secret_header_conflict" to t(
            "A secret header has the same name as another header.",
            "Un'intestazione segreta ha lo stesso nome di un'altra intestazione.",
        ),
        "secret_missing" to t(
            "This rule uses a secret that is not saved on this phone: add it in System › Secrets.",
            "Questa regola usa un segreto non salvato su questo telefono: aggiungilo in Sistema › Segreti.",
        ),

        // --- 0.5.1 · azioni privilegiate tipizzate ----------------------------------------------
        "priv_pkg_invalid" to t(
            "The app package is missing, malformed or a \${variable}: it must be written out in full, like com.example.app.",
            "Il package dell'app manca, non è valido o è una \${variabile}: va scritto per intero, come com.example.app.",
        ),
        "priv_target_forbidden" to t(
            "A rule cannot change Argus, the launcher, the keyboard, WebView or an essential system app (system UI, phone, Settings, permissions, Google services, Shizuku, root managers).",
            "Una regola non può modificare Argus, il launcher, la tastiera, WebView o un'app di sistema essenziale (interfaccia di sistema, telefono, Impostazioni, permessi, servizi Google, Shizuku, gestori root).",
        ),
        "priv_permission_invalid" to t(
            "Only runtime permissions of the allowed list can be granted or revoked (location, camera, microphone, contacts, SMS, phone, calendar, files and media, notifications, body sensors, nearby devices).",
            "Si possono concedere o revocare solo i permessi runtime dell'elenco ammesso (posizione, fotocamera, microfono, contatti, SMS, telefono, calendario, file e media, notifiche, sensori del corpo, dispositivi vicini).",
        ),
        "app_control_freeze_review" to t(
            "Freezing disables the app: it disappears from the launcher and cannot start until it is unfrozen.",
            "Congelare disattiva l'app: sparisce dal launcher e non può partire finché non viene riattivata.",
        ),
        // 0.7.2: controllo fatto sul telefono all'approvazione; solo avviso, la regola resta armabile.
        "app_control_freeze_system" to t(
            "This rule freezes an app that came with the phone. That is fine for preinstalled apps you do not use, but some are needed by the system: freeze it only if you know it is safe.",
            "Questa regola congela un'app preinstallata sul telefono. Va bene per le app del produttore che non usi, ma alcune servono al sistema: congelala solo se sai che si può.",
        ),
        "app_permission_revoke_review" to t(
            "Revoking a permission removes an access from the app, and Android may close it.",
            "Revocare un permesso toglie un accesso all'app, e Android può chiuderla.",
        ),
        // --- Macro sull'interfaccia (0.5.1) ----------------------------------------------------
        "ui_steps_empty" to t(
            "The screen macro has no steps.",
            "La macro sullo schermo non ha passi.",
        ),
        "ui_steps_too_many" to t(
            "A screen macro can have at most 20 steps.",
            "Una macro sullo schermo può avere al massimo 20 passi.",
        ),
        "ui_pkg_invalid" to t(
            "The app to open is not a valid package name (it is fixed: no \${variable}).",
            "L'app da aprire non è un nome di package valido (è fisso: niente \${variabile}).",
        ),
        "ui_pkg_forbidden" to t(
            "A screen macro cannot act on Argus, Settings, the system interface, the package installer, the Play Store, permission, VPN or certificate dialogs, Shizuku, root managers or the phone maker's security apps.",
            "Una macro sullo schermo non può agire su Argus, Impostazioni, interfaccia di sistema, installatore di pacchetti, Play Store, dialoghi dei permessi, della VPN o dei certificati, Shizuku, gestori root né sulle app di sicurezza del produttore.",
        ),
        // Un errore per passo (0.7.0): il numero del passo sta nel `detail` e si antepone al testo.
        "ui_step_wait_no_target" to t(
            "A \"wait_for\" with no text and no id waits for the app to open, but the macro has no app to open (pkg). Give it a text or an id, or set pkg.",
            "Un'attesa senza testo né id aspetta che l'app si apra, ma la macro non ha un'app da aprire (pkg). Indica un testo o un id, oppure imposta pkg.",
        ),
        "ui_step_selector_missing" to t(
            "The step needs a text, an id or a description to find the element.",
            "Il passo ha bisogno di un testo, di un id o di una descrizione per trovare l'elemento.",
        ),
        "ui_step_selector_empty" to t(
            "A text, an id or a description is empty: fill it in or leave it out.",
            "Un testo, un id o una descrizione è vuoto: compilalo oppure toglilo.",
        ),
        "ui_step_selector_too_long" to t(
            "A text, an id or a description is longer than 200 characters.",
            "Un testo, un id o una descrizione supera i 200 caratteri.",
        ),
        "ui_step_selector_control" to t(
            "A text, an id or a description contains control characters.",
            "Un testo, un id o una descrizione contiene caratteri di controllo.",
        ),
        "ui_step_timeout" to t(
            "The wait must last from 0.1 to 15 seconds (timeoutMs from 100 to 15000).",
            "L'attesa deve durare da 0,1 a 15 secondi (timeoutMs da 100 a 15000).",
        ),
        "ui_step_index" to t(
            "The match number (index) must be from 0 to 50.",
            "Il numero di corrispondenza (index) deve andare da 0 a 50.",
        ),
        "ui_step_type_empty" to t(
            "The text to type is empty.",
            "Il testo da scrivere è vuoto.",
        ),
        "ui_step_type_too_long" to t(
            "The text to type is longer than 1000 characters.",
            "Il testo da scrivere supera i 1000 caratteri.",
        ),
        "ui_step_interpolated" to t(
            "Only the text of a \"type\" step can contain a \${variable}; everything else in the macro is fixed.",
            "Solo il testo di un passo \"scrivi\" può contenere una \${variabile}: il resto della macro è fisso.",
        ),
        "ui_steps_external_trigger" to t(
            "A screen macro only starts from time, location, connectivity, sensor, screen, battery, audio, mode or manual triggers, or a whitelisted one-to-one WhatsApp chat. Not from SMS, calls, media or an app opening or closing: anyone can cause those.",
            "Una macro sullo schermo parte solo da trigger a tempo, luogo, connettività, sensore, schermo, batteria, audio, modalità o avvio manuale, oppure da una chat WhatsApp 1:1 in whitelist. Non da SMS, chiamate, media né dall'apertura o chiusura di un'app, perché chiunque può provocarli.",
        ),
        "ui_steps_review" to t(
            "The macro acts on the screen like you would: it taps, types and scrolls in the app, exactly as listed.",
            "La macro agisce sullo schermo come faresti tu: tocca, scrive e scorre nell'app, esattamente come elencato.",
        ),
    )

    /** Tutti i codici con testo dedicato (usato dal test di copertura). */
    val knownCodes: Set<String> get() = table.keys

    fun isKnown(code: String): Boolean = code in table

    /** Testo del codice nella lingua; sconosciuto → generico col codice tra parentesi. */
    fun text(code: String, language: RenderLanguage): String {
        val known = table[code]
        if (known != null) return language.pick(known.en, known.it)
        val shown = sanitize(code).ifBlank { "?" }
        return language.pick(
            "Unrecognized validation problem ($shown).",
            "Problema di validazione non riconosciuto ($shown).",
        )
    }

    /** Come [text], completando con [ValidationIssue.detail] i codici che ne hanno bisogno. */
    fun text(issue: ValidationIssue, language: RenderLanguage): String {
        val base = text(issue.code, language)
        val detail = issue.detail?.let(::sanitize)?.takeIf { it.isNotBlank() }
        return when {
            issue.code in DETAIL_CODES && detail != null -> "$base ($detail)"
            issue.code in STEP_CODES && detail != null && detail.all(Char::isDigit) ->
                language.pick("Step $detail: ", "Passo $detail: ") + base
            else -> base
        }
    }

    /** Elenco di codici separati da virgola (audit VALIDATION_REJECTED): un testo per codice. */
    fun textList(codes: String, language: RenderLanguage): String =
        codes.split(',').map(String::trim).filter(String::isNotEmpty)
            .joinToString(" ") { text(it, language) }

    /** Solo caratteri innocui in un testo derivato da dati strutturati; il resto diventa «_». */
    private fun sanitize(raw: String): String =
        raw.take(64).map { if (it.isLetterOrDigit() || it in "._-") it else '_' }.joinToString("")
}
