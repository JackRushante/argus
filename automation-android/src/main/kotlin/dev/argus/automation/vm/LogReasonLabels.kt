package dev.argus.automation.vm

import dev.argus.ui.presentation.RenderLanguage
import java.util.Locale

/**
 * Etichette leggibili dei codici-motivo che finiscono nel Log (audit e journal). I codici sono
 * costanti emesse dall'app (mai testo dell'utente); un codice senza etichetta si mostra col codice
 * stesso come dettaglio tecnico.
 */
internal object LogReasonLabels {
    private data class Label(val en: String, val it: String)

    private val labels: Map<String, Label> = mapOf(
        // --- Codici arrivati con la 0.3.6 (permessi, Shizuku, DND, esecuzioni interrotte) ---
        "foreground_service_denied" to Label(
            "Android did not allow the foreground service",
            "Android non ha permesso il servizio in primo piano",
        ),
        "location_disabled" to Label("location is turned off", "la localizzazione è spenta"),
        "shizuku_unavailable" to Label("Shizuku is not running", "Shizuku non è attivo"),
        "shizuku_timeout" to Label("Shizuku did not respond in time", "Shizuku non ha risposto in tempo"),
        "shizuku_unsupported" to Label("Shizuku version is too old", "la versione di Shizuku è troppo vecchia"),
        "dnd_change_not_applied" to Label(
            "Android did not apply the Do Not Disturb change",
            "Android non ha applicato il cambio di Non disturbare",
        ),
        "one_shot_in_past" to Label(
            "the one-time rule's time has already passed",
            "l'orario della regola una tantum è già passato",
        ),
        "execution_interrupted" to Label(
            "execution interrupted, the app was closed",
            "esecuzione interrotta, l'app è stata chiusa",
        ),
        // --- Blocchi di policy al momento dello scatto ---
        "approval_fingerprint_mismatch" to Label(
            "the rule changed after it was approved",
            "la regola è cambiata dopo l'approvazione",
        ),
        "capability_snapshot_unavailable" to Label(
            "device capabilities could not be read",
            "le capacità del dispositivo non sono leggibili",
        ),
        "capability_unavailable" to Label(
            "a required capability is not available",
            "una capacità necessaria non è disponibile",
        ),
        "capability_requirements_mismatch" to Label(
            "the capabilities the rule needs changed",
            "le capacità richieste dalla regola sono cambiate",
        ),
        "live_confirmation_required" to Label(
            "live confirmation required",
            "serve una conferma in tempo reale",
        ),
        "reply_event_unverified" to Label(
            "the notification could not be verified for a reply",
            "la notifica non è verificabile per rispondere",
        ),
        "reply_notification_unavailable" to Label(
            "the notification to reply to is no longer available",
            "la notifica a cui rispondere non è più disponibile",
        ),
        "schema_incompatible" to Label(
            "the rule format is not compatible with this version",
            "il formato della regola non è compatibile con questa versione",
        ),
        "shell_external_trigger" to Label(
            "shell commands cannot run from an external trigger",
            "i comandi shell non possono partire da un trigger esterno",
        ),
        "validation_failed" to Label("the rule no longer passes validation", "la regola non supera più la validazione"),
        // --- Arresti dei programmi (cicli, condizioni, variabili) ---
        "invalid_program" to Label("the rule program is not valid", "il programma della regola non è valido"),
        "trigger_mismatch" to Label("the event does not match the trigger", "l'evento non corrisponde al trigger"),
        "binding_unavailable" to Label("a variable could not be filled", "una variabile non è stata valorizzata"),
        "binding_state_unavailable" to Label(
            "a variable needs a state that could not be read",
            "una variabile richiede uno stato non leggibile",
        ),
        "condition_state_unavailable" to Label(
            "required state unavailable",
            "stato necessario non disponibile",
        ),
        "sim_unknown" to Label(
            "the SIM of the call or SMS could not be determined",
            "non è stato possibile capire la SIM della chiamata o dell'SMS",
        ),
        "variable_unavailable" to Label("a variable has no value", "una variabile non ha valore"),
        "interpolation_policy_missing" to Label(
            "a text template has no approved policy",
            "un modello di testo non ha una policy approvata",
        ),
        "interpolation_malformed" to Label("a text template is malformed", "un modello di testo è malformato"),
        "interpolation_too_long" to Label("a text template is too long", "un modello di testo è troppo lungo"),
        "resolved_action_invalid" to Label(
            "the action became invalid after filling variables",
            "l'azione non è più valida dopo aver inserito le variabili",
        ),
        "taint_blocked" to Label(
            "external content is not allowed in this action",
            "il contenuto esterno non è ammesso in questa azione",
        ),
        "remote_egress_blocked" to Label(
            "private data cannot be sent to a remote service",
            "i dati privati non possono andare a un servizio remoto",
        ),
        "p4_invoke_llm_v2_unsupported" to Label(
            "this AI action is not supported in a program",
            "questa azione AI non è supportata in un programma",
        ),
        "deadline_exceeded" to Label("the rule ran for too long", "la regola è durata troppo a lungo"),
        "generative_call_limit" to Label(
            "too many AI calls in one run, at most 30",
            "troppe chiamate AI in una sola esecuzione, al massimo 30",
        ),
        "capture_missing" to Label("the result to keep was missing", "il risultato da conservare mancava"),
        "capture_too_long" to Label("the result to keep is too long", "il risultato da conservare è troppo lungo"),
        "while_count_unavailable" to Label(
            "the repeat count could not be read",
            "il numero di ripetizioni non è leggibile",
        ),
        "cancelled" to Label("execution cancelled", "esecuzione annullata"),
        // --- Pianificazione e attivazione ---
        "scheduling_failed" to Label("the schedule could not be set", "la pianificazione non è riuscita"),
        "expired" to Label("the time has already passed", "l'orario è già passato"),
        "dispatch_failed" to Label("the scheduled run could not start", "l'esecuzione pianificata non è partita"),
        "reschedule_failed" to Label("the next run could not be scheduled", "la prossima esecuzione non è pianificabile"),
        "reschedule_expired" to Label("the next run time has already passed", "l'orario della prossima esecuzione è già passato"),
        "registrar_failed" to Label("the rule could not be registered", "la regola non si è potuta registrare"),
        "review_required" to Label("the rule needs a review first", "la regola va prima rivista"),
        "immediate_dispatch_failed" to Label("the immediate run could not start", "l'esecuzione immediata non è partita"),
        // --- 0.4.1: azioni senza Shizuku e richiesta HTTP ---
        "deferred_to_notification" to Label(
            "Android blocks opening it from the background: a notification asks you to tap",
            "Android blocca l'apertura dal background: una notifica chiede di toccare",
        ),
        "activity_start_blocked" to Label(
            "Android blocked opening it from the background",
            "Android ha bloccato l'apertura dal background",
        ),
        "tts_unavailable" to Label(
            "no text-to-speech engine is installed",
            "nessun motore di sintesi vocale installato",
        ),
        "tts_failed" to Label(
            "the text-to-speech engine reported an error",
            "il motore di sintesi vocale ha dato un errore",
        ),
        "tts_timeout" to Label(
            "the reading did not finish in time",
            "la lettura non è finita in tempo",
        ),
        "write_settings_unavailable" to Label(
            "the \"Modify system settings\" access is missing",
            "manca l'accesso a \"Modifica impostazioni di sistema\"",
        ),
        "settings_write_failed" to Label(
            "Android did not accept the setting",
            "Android non ha accettato l'impostazione",
        ),
        "http_request_invalid" to Label(
            "the request is not valid (address, headers or body)",
            "la richiesta non è valida (indirizzo, intestazioni o body)",
        ),
        "http_timeout" to Label("the request took too long", "la richiesta ha impiegato troppo tempo"),
        "http_network_error" to Label("the server could not be reached", "il server non è raggiungibile"),
        "http_tls_error" to Label("the secure connection failed", "la connessione sicura non è riuscita"),
        "http_redirect_blocked" to Label(
            "the server redirected to a different address",
            "il server ha rimandato a un altro indirizzo",
        ),
        "http_too_many_redirects" to Label("too many redirects", "troppi reindirizzamenti"),
        // --- 0.8: risposta catturata e segreti della cassaforte (mai il valore, mai il nome) ---
        "http_cleartext_secret" to Label(
            "a secret cannot travel unencrypted",
            "un segreto non può viaggiare senza cifratura",
        ),
        "http_secret_missing" to Label(
            "a secret the rule uses is no longer saved",
            "un segreto usato dalla regola non è più salvato",
        ),
        "http_secret_invalid" to Label(
            "a secret cannot be sent in a header (only plain ASCII characters)",
            "un segreto non si può inviare in un'intestazione (solo caratteri ASCII semplici)",
        ),
        "http_capture_not_json" to Label("the response is not JSON", "la risposta non è JSON"),
        "http_capture_path_missing" to Label(
            "the response has nothing at the requested path",
            "la risposta non ha nulla nel percorso richiesto",
        ),
        "http_capture_not_scalar" to Label(
            "the requested part of the response is not a text, a number or yes/no",
            "la parte richiesta della risposta non è un testo, un numero o sì/no",
        ),
        "http_capture_too_long" to Label(
            "the response to keep is over 4096 characters",
            "la risposta da conservare supera 4096 caratteri",
        ),
        "http_capture_invalid_chars" to Label(
            "the response contains control characters",
            "la risposta contiene caratteri di controllo",
        ),
        "http_capture_response_too_large" to Label(
            "the response is over 64 KB",
            "la risposta supera 64 KB",
        ),
        "secret_deleted" to Label("a secret it uses was deleted", "un segreto che usa è stato eliminato"),
        "json_quote_context" to Label(
            "external data in a JSON body must sit inside a quoted string",
            "un dato esterno in un body JSON deve stare dentro una stringa tra virgolette",
        ),
        "shell_quote_context" to Label(
            "external data sits where the shell command cannot keep it inert",
            "un dato esterno è in un punto del comando shell dove non resta inerte",
        ),
        "shell_numeric_context" to Label(
            "the shell command expected a whole number and the external data was not one",
            "il comando shell si aspettava un numero intero e il dato esterno non lo era",
        ),
        "write_setting_key_interpolated" to Label(
            "the setting name must be literal",
            "il nome dell'impostazione deve essere scritto per esteso",
        ),
        "url_host_changed" to Label(
            "the filled-in address pointed to a different site than the approved one",
            "l'indirizzo completato portava a un sito diverso da quello approvato",
        ),
        // --- 0.5.1: azioni privilegiate tipizzate ---
        "target_forbidden" to Label(
            "Argus, the launcher, the keyboard, WebView and essential system apps cannot be changed by a rule",
            "Argus, il launcher, la tastiera, WebView e le app di sistema essenziali non si possono modificare con una regola",
        ),
        "protected_apps_unknown" to Label(
            "Argus could not read which apps this phone needs (launcher, keyboard, WebView), so it changed nothing",
            "Argus non è riuscito a leggere quali app servono al telefono (launcher, tastiera, WebView), quindi non ha cambiato nulla",
        ),
        "nfc_unavailable" to Label("this phone has no NFC", "questo telefono non ha l'NFC"),
        "permission_not_applied" to Label(
            "Android did not apply the permission change (the app may not use that permission)",
            "Android non ha applicato il cambio di permesso (l'app potrebbe non usare quel permesso)",
        ),
        "screenshot_save_failed" to Label(
            "the screenshot could not be saved",
            "non è stato possibile salvare la schermata",
        ),
        "screen_capture_failed" to Label(
            "the screenshot could not be taken",
            "non è stato possibile catturare la schermata",
        ),
        "screen_capture_invalid" to Label(
            "the screen capture was not a valid image",
            "la cattura dello schermo non è un'immagine valida",
        ),
        // --- 0.8 scaffold: un tipo dietro un FeatureGate spento (interpolatore ed esecutore) ---
        "not_available_yet" to Label(
            "this is not available in this version",
            "non disponibile in questa versione",
        ),
        // --- 0.8: SMS, chiamate, Intent, filtro chiamate ---
        "sms_rate_limited" to Label(
            "limit reached: at most 10 SMS an hour",
            "limite raggiunto: al massimo 10 SMS l'ora",
        ),
        "sms_destination_rate_limited" to Label(
            "limit reached: at most 3 SMS an hour to the same number",
            "limite raggiunto: al massimo 3 SMS l'ora allo stesso numero",
        ),
        "call_rate_limited" to Label(
            "limit reached: at most 3 calls an hour",
            "limite raggiunto: al massimo 3 chiamate l'ora",
        ),
        "telephony_rate_ledger_unavailable" to Label(
            "not sent: the hourly SMS and call count could not be saved",
            "non inviato: non si è potuto salvare il conteggio orario di SMS e chiamate",
        ),
        "sms_number_not_sender" to Label(
            "the SMS recipient is not the number that called or texted",
            "il destinatario dell'SMS non è il numero che ha chiamato o scritto",
        ),
        "sms_number_invalid" to Label(
            "the SMS recipient is not a valid phone number",
            "il destinatario dell'SMS non è un numero valido",
        ),
        "telephony_unavailable" to Label(
            "this phone cannot send SMS or make calls",
            "questo telefono non può inviare SMS né fare chiamate",
        ),
        "sms_send_permission_missing" to Label(
            "the permission to send SMS is missing",
            "manca il permesso per inviare SMS",
        ),
        "call_permission_missing" to Label(
            "the permission to make calls is missing",
            "manca il permesso per fare chiamate",
        ),
        "intent_unresolved" to Label(
            "no app on the phone accepts this Intent",
            "nessuna app del telefono accetta questo Intent",
        ),
        "intent_target_forbidden" to Label(
            "an Intent cannot be sent to Argus itself",
            "un Intent non può essere rivolto ad Argus stesso",
        ),
        "screen_call_known_caller" to Label(
            "the caller is in your contacts: the rule is only for unknown callers",
            "chi chiama è nei tuoi contatti: la regola vale solo per gli sconosciuti",
        ),
        "screen_call_caller_unverified" to Label(
            "it was not possible to check whether the caller is in your contacts, so the rule did not run",
            "non si è potuto verificare se chi chiama è nei tuoi contatti, quindi la regola non è partita",
        ),
        "screen_call_not_applied" to Label(
            "the call screening did not decide this call",
            "il filtro chiamate non ha deciso questa chiamata",
        ),
        // --- 0.8: valori conservati e modalità ---
        "stored_type_mismatch" to Label(
            "the saved variable has a different type",
            "la variabile salvata è di un altro tipo",
        ),
        "stored_value_invalid" to Label(
            "the value to save is not valid (too long or not a number)",
            "il valore da salvare non è valido (troppo lungo o non numerico)",
        ),
        "stored_key_limit" to Label(
            "there are already 64 saved variables",
            "ci sono già 64 variabili salvate",
        ),
        "stored_key_invalid" to Label("the variable name is not valid", "il nome della variabile non è valido"),
        "stored_unavailable" to Label(
            "the saved variables could not be read or written",
            "non è stato possibile leggere o scrivere le variabili salvate",
        ),
        "stored_unresolved" to Label(
            "the value to save was not prepared by the program",
            "il valore da salvare non è stato preparato dal programma",
        ),
        "user_mode_unknown" to Label("the mode no longer exists", "la modalità non esiste più"),
        "user_mode_unavailable" to Label(
            "the modes could not be read or changed",
            "non è stato possibile leggere o cambiare la modalità",
        ),
        "user_mode_renamed" to Label(
            "a mode used by this rule was renamed",
            "una modalità usata da questa regola è stata rinominata",
        ),
        "user_mode_deleted" to Label(
            "a mode used by this rule was deleted",
            "una modalità usata da questa regola è stata eliminata",
        ),
        // --- 0.8: regole-intervallo («finché…, poi rimetti com'era») ---
        "span_exit" to Label("the rule ended and put the values back", "la regola è finita e ha rimesso i valori"),
        "span_value_unreadable" to Label(
            "a value could not be read before the change: it will not be put back",
            "un valore non si è potuto leggere prima del cambio: non verrà rimesso",
        ),
        "span_restore_failed" to Label("a value could not be put back", "un valore non si è potuto rimettere"),
        "span_restore_capability_unavailable" to Label(
            "a value was not put back: what it needs is not available",
            "un valore non è stato rimesso: manca ciò che serve per farlo",
        ),
        "span_restored_rule_changed" to Label(
            "the rule was switched off, deleted or changed while in progress: values put back",
            "la regola è stata spenta, eliminata o modificata mentre era in corso: valori rimessi",
        ),
        "span_exit_actions_cooldown" to Label(
            "values put back; the end actions were skipped by the pause",
            "valori rimessi; le azioni di fine saltate per la pausa",
        ),
        // --- 0.8: «chiedimi prima di eseguire», domande con pulsanti, risposte AI vincolate ---
        "confirmation_requested" to Label("waiting for your confirmation", "in attesa della tua conferma"),
        "confirmation_pending" to Label(
            "a confirmation for this rule is already waiting",
            "c'è già una conferma in attesa per questa regola",
        ),
        "confirmation_unavailable" to Label(
            "could not ask for confirmation (notifications are off)",
            "impossibile chiedere conferma (notifiche spente)",
        ),
        "confirmation_cancelled" to Label("you cancelled it", "l'hai annullata"),
        "confirmation_expired" to Label("no answer in time, not run", "nessuna risposta in tempo, non eseguita"),
        "confirmation_stale" to Label(
            "the rule changed or was switched off before you confirmed",
            "la regola è cambiata o è stata spenta prima della conferma",
        ),
        "ask_timeout" to Label("no answer to the question in time", "nessuna risposta alla domanda in tempo"),
        "ask_timeout_default" to Label("no answer, the default choice was used", "nessuna risposta, usata la scelta predefinita"),
        "ask_unavailable" to Label("the question could not be asked", "la domanda non si è potuta porre"),
        "ask_notification_unavailable" to Label(
            "the question could not be shown (notifications are off)",
            "la domanda non si è potuta mostrare (notifiche spente)",
        ),
        "ask_answer_invalid" to Label("the answer was not one of the choices", "la risposta non era una delle scelte"),
        "ask_failed" to Label("the question failed", "la domanda non è riuscita"),
        "ask_outside_program" to Label("a question can only run inside its rule", "una domanda funziona solo dentro la sua regola"),
        "ask_resume_stale" to Label(
            "the rule changed or was switched off before the answer, it did not go on",
            "la regola è cambiata o è stata spenta prima della risposta, non è proseguita",
        ),
        "ask_resume_invalid" to Label(
            "the saved question did not match the rule, it did not go on",
            "la domanda salvata non corrispondeva alla regola, non è proseguita",
        ),
        "llm_output_invalid" to Label(
            "the AI did not answer with one of the allowed answers",
            "l'AI non ha risposto con una delle risposte ammesse",
        ),
        // --- 0.4.1: «Pausa automazioni» ---
        "paused" to Label(
            "automations are paused",
            "le automazioni sono in pausa",
        ),
        // --- 0.7.2: pausa di un gruppo di regole (etichetta) ---
        "paused_group" to Label(
            "a label group of this rule is paused",
            "un gruppo (etichetta) di questa regola è in pausa",
        ),
        // --- 0.5.1: macro sullo schermo (Accessibilità) ---
        "ui_steps_external_trigger" to Label(
            "a screen macro cannot start from this trigger",
            "una macro sullo schermo non può partire da questo trigger",
        ),
        "ui_service_unavailable" to Label(
            "the Accessibility service of Argus is not on",
            "il servizio di Accessibilità di Argus non è attivo",
        ),
        "ui_notification_unavailable" to Label(
            "the macro needs the notification with Stop, and notifications are off",
            "la macro richiede la notifica con Ferma, e le notifiche sono spente",
        ),
        "ui_busy" to Label(
            "another screen macro is already running",
            "un'altra macro sullo schermo è già in corso",
        ),
        "ui_forbidden_screen" to Label(
            "the macro reached a screen it may not touch (Argus, Settings, system, permission or security screens)",
            "la macro è arrivata su una schermata che non può toccare (Argus, Impostazioni, sistema, permessi o sicurezza)",
        ),
        "ui_wrong_app" to Label(
            "another app came to the front, so the macro stopped before touching it",
            "è passata davanti un'altra app, quindi la macro si è fermata prima di toccarla",
        ),
        "ui_open_failed" to Label(
            "the app did not come to the front",
            "l'app non è passata in primo piano",
        ),
        "ui_element_not_found" to Label(
            "the element to tap was not on the screen",
            "l'elemento da toccare non era sullo schermo",
        ),
        "ui_check_failed" to Label(
            "a check on the screen did not hold",
            "un controllo sullo schermo non è andato a buon fine",
        ),
        "ui_timeout" to Label(
            "the element or the app did not appear in time",
            "l'elemento o l'app non è comparso in tempo",
        ),
        "ui_macro_timeout" to Label(
            "the screen macro ran for more than 60 seconds",
            "la macro sullo schermo è durata più di 60 secondi",
        ),
        "ui_stopped" to Label(
            "you stopped the screen macro",
            "hai fermato la macro sullo schermo",
        ),
        "ui_click_failed" to Label(
            "Android did not accept the tap",
            "Android non ha accettato il tocco",
        ),
        "ui_input_failed" to Label(
            "there was no text field in focus to type into",
            "nessun campo di testo attivo in cui scrivere",
        ),
        "ui_scroll_failed" to Label(
            "there was nothing to scroll",
            "non c'era niente da scorrere",
        ),
        "ui_action_failed" to Label(
            "Android did not accept the Back or Home press",
            "Android non ha accettato il tasto Indietro o Home",
        ),
        // --- 0.8: the copy of a rule kept to run before the first unlock, refused before unlock ---
        "before_unlock_copy_corrupt" to Label(
            "the copy kept to run before unlock was damaged",
            "la copia per lo scatto prima dello sblocco era danneggiata",
        ),
        "before_unlock_not_armed" to Label(
            "the copy kept to run before unlock was not of an armed rule",
            "la copia per lo scatto prima dello sblocco non era di una regola armata",
        ),
        "before_unlock_not_qualifying" to Label(
            "the rule cannot run before unlock",
            "la regola non può scattare prima dello sblocco",
        ),
        "before_unlock_invalid" to Label(
            "the copy kept to run before unlock no longer passes validation",
            "la copia per lo scatto prima dello sblocco non supera più la validazione",
        ),
        "before_unlock_duplicate" to Label(
            "the copy kept to run before unlock held the rule twice",
            "la copia per lo scatto prima dello sblocco conteneva la regola due volte",
        ),
        "before_unlock_too_many" to Label(
            "too many rules to run before unlock",
            "troppe regole da far scattare prima dello sblocco",
        ),
        "before_unlock_not_allowed" to Label(
            "this action cannot run before unlock",
            "questa azione non può essere eseguita prima dello sblocco",
        ),
        // --- Esiti delle azioni di base, della shell e delle azioni AI ---
        "action_failed" to Label(
            "the action failed",
            "l'azione non è riuscita",
        ),
        "action_invalid" to Label(
            "the action has values that are not valid",
            "l'azione ha valori non validi",
        ),
        "executor_exception" to Label(
            "the action failed with an unexpected error",
            "l'azione è fallita per un errore imprevisto",
        ),
        "base_executor_unavailable" to Label(
            "this action is not available right now",
            "questa azione non è disponibile ora",
        ),
        "unsupported_phase" to Label(
            "this action cannot run at this point of the rule",
            "questa azione non può essere eseguita in questo punto della regola",
        ),
        "p4_not_yet_executable" to Label(
            "this action cannot run at this point of the rule",
            "questa azione non può essere eseguita in questo punto della regola",
        ),
        "p4_capture_unavailable" to Label(
            "the result of this action cannot be kept",
            "il risultato di questa azione non si può conservare",
        ),
        "alarm_app_unresolved" to Label(
            "no clock app accepted the request",
            "nessuna app orologio ha accettato la richiesta",
        ),
        "clipboard_source_missing" to Label(
            "there was no text to copy",
            "non c'era un testo da copiare",
        ),
        "clipboard_write_failed" to Label(
            "the clipboard could not be written",
            "non è stato possibile scrivere negli appunti",
        ),
        "extraction_regex_invalid" to Label(
            "the pattern used to pick the text is not valid",
            "il modello per estrarre il testo non è valido",
        ),
        "otp_none_in_message" to Label(
            "no code in the message",
            "nessun codice nel messaggio",
        ),
        "otp_not_found" to Label(
            "no code in the message",
            "nessun codice nel messaggio",
        ),
        "dnd_policy_unavailable" to Label(
            "the Do Not Disturb access is missing",
            "manca l'accesso a Non disturbare",
        ),
        "ringer_policy_unavailable" to Label(
            "changing the ringer needs the Do Not Disturb access",
            "per cambiare la suoneria serve l'accesso a Non disturbare",
        ),
        "volume_policy_unavailable" to Label(
            "muting needs the Do Not Disturb access",
            "per azzerare il volume serve l'accesso a Non disturbare",
        ),
        "ringer_mode_invalid" to Label(
            "the ringer mode is not valid",
            "la modalità della suoneria non è valida",
        ),
        "volume_change_not_applied" to Label(
            "Android did not apply the volume change",
            "Android non ha applicato il cambio di volume",
        ),
        "ringer_change_not_applied" to Label(
            "Android did not apply the ringer change",
            "Android non ha applicato il cambio di suoneria",
        ),
        "launch_app_unresolved" to Label(
            "the app could not be opened (is it installed?)",
            "non è stato possibile aprire l'app (è installata?)",
        ),
        "open_url_invalid" to Label(
            "the address is not valid",
            "l'indirizzo non è valido",
        ),
        "settings_screen_unresolved" to Label(
            "this settings screen is not on the phone",
            "questa schermata delle impostazioni non esiste sul telefono",
        ),
        "torch_unavailable" to Label(
            "the flashlight is not available",
            "la torcia non è disponibile",
        ),
        "vibrator_unavailable" to Label(
            "the phone cannot vibrate",
            "il telefono non può vibrare",
        ),
        "gesture_sensor_failed" to Label(
            "the gesture sensor did not start",
            "il sensore del gesto non è partito",
        ),
        "request_trigger_sensor_failed" to Label(
            "the sensor did not start",
            "il sensore non è partito",
        ),
        "request_trigger_sensor_rejected" to Label(
            "Android refused to start the sensor",
            "Android ha rifiutato l'avvio del sensore",
        ),
        "reply_package_untrusted" to Label(
            "replies are not allowed in that app",
            "in quella app le risposte non sono ammesse",
        ),
        "shell_capture_unavailable" to Label(
            "the command output cannot be kept",
            "l'uscita del comando non si può conservare",
        ),
        "shell_output_too_large" to Label(
            "the command output is too long",
            "l'uscita del comando è troppo lunga",
        ),
        "shell_timeout" to Label(
            "the command took too long",
            "il comando ha impiegato troppo tempo",
        ),
        "shell_unavailable" to Label(
            "the privileged shell is not available",
            "la shell privilegiata non è disponibile",
        ),
        "generative_lane_unavailable" to Label(
            "AI actions are not available right now",
            "le azioni AI non sono disponibili ora",
        ),
        "lane_failed" to Label(
            "the AI action failed",
            "l'azione AI non è riuscita",
        ),
        "brain_failed" to Label(
            "the AI did not give a usable answer",
            "l'AI non ha dato una risposta utilizzabile",
        ),
        "act_timeout" to Label(
            "the AI did not answer in time",
            "l'AI non ha risposto in tempo",
        ),
        "action_contract_invalid" to Label(
            "the AI action is not valid",
            "l'azione AI non è valida",
        ),
        "action_changed" to Label(
            "the AI action no longer matches the approved rule",
            "l'azione AI non corrisponde più alla regola approvata",
        ),
        "approval_changed" to Label(
            "the rule changed after it was approved",
            "la regola è cambiata dopo l'approvazione",
        ),
        "rule_inactive" to Label(
            "the rule was switched off",
            "la regola è stata spenta",
        ),
        "rule_missing" to Label(
            "the rule no longer exists",
            "la regola non esiste più",
        ),
        "capture_required" to Label(
            "the AI answer had nowhere to be kept",
            "la risposta dell'AI non aveva dove essere conservata",
        ),
        "channel_expired" to Label(
            "the time to reply ran out",
            "il tempo per rispondere è scaduto",
        ),
        "notify_failed" to Label(
            "the notification could not be shown",
            "non è stato possibile mostrare la notifica",
        ),
        "reply_channel_unavailable" to Label(
            "the chat could no longer be replied to",
            "non era più possibile rispondere in quella chat",
        ),
        "reply_send_failed" to Label(
            "the reply was not sent",
            "la risposta non è stata inviata",
        ),
        "budget_exceeded" to Label(
            "the AI spending limit was reached",
            "raggiunto il limite di spesa AI",
        ),
        "budget_unpriced_model" to Label(
            "the model has no price, so the spending limit cannot be checked",
            "il modello non ha un prezzo, quindi il limite di spesa non si può controllare",
        ),
        "bridge_configuration" to Label(
            "the AI provider is not set up",
            "il provider AI non è configurato",
        ),
        "bridge_timeout" to Label(
            "the AI provider did not answer in time",
            "il provider AI non ha risposto in tempo",
        ),
        "bridge_network" to Label(
            "the AI provider could not be reached",
            "il provider AI non è raggiungibile",
        ),
        "bridge_auth" to Label(
            "the AI provider refused the key",
            "il provider AI ha rifiutato la chiave",
        ),
        "bridge_http" to Label(
            "the AI provider returned an error",
            "il provider AI ha restituito un errore",
        ),
        "bridge_protocol" to Label(
            "the AI provider sent an unreadable answer",
            "il provider AI ha mandato una risposta illeggibile",
        ),
        "bridge_rate_limit" to Label(
            "the AI provider is busy (too many requests)",
            "il provider AI è occupato (troppe richieste)",
        ),
        "bridge_budget" to Label(
            "the AI provider has no credit left",
            "credito del provider AI esaurito",
        ),
        // --- Codici generici (nessun motivo più preciso disponibile) ---
        "execution_error" to Label("unspecified error", "errore non specificato"),
        "policy_blocked" to Label("unspecified policy", "policy non specificata"),
        "arm_failed" to Label("unspecified reason", "motivo non specificato"),
        "enable_failed" to Label("unspecified reason", "motivo non specificato"),
    )

    val knownCodes: Set<String> get() = labels.keys

    /** Etichetta nella lingua richiesta, o null se il codice non è noto. */
    fun label(code: String, l: RenderLanguage): String? =
        labels[code]?.let { l.pick(it.en, it.it) } ?: commandExitLabel(code, l) ?: httpStatusLabel(code, l) ?: providerStatusLabel(code, l)

    /** Chiamata HTTP finita con un codice non 2xx (`http_status_<n>`): conta il codice, mai il corpo. */
    private fun httpStatusLabel(code: String, l: RenderLanguage): String? {
        val status = HTTP_STATUS.matchEntire(code)?.groupValues?.get(1) ?: return null
        return l.pick("the server answered with status $status", "il server ha risposto con stato $status")
    }

    /** Errore HTTP del provider AI (`bridge_http_<status>`). */
    private fun providerStatusLabel(code: String, l: RenderLanguage): String? {
        val status = PROVIDER_STATUS.matchEntire(code)?.groupValues?.get(1) ?: return null
        return l.pick("the AI provider answered with status $status", "il provider AI ha risposto con stato $status")
    }

    /**
     * Comandi della shell privilegiata finiti con un codice d'uscita (`<operazione>_exit_<n>`, es.
     * `set_wifi_exit_1`): l'operazione è un nome interno, il codice d'uscita è l'informazione utile.
     */
    private fun commandExitLabel(code: String, l: RenderLanguage): String? {
        val exit = COMMAND_EXIT.matchEntire(code)?.groupValues?.get(1) ?: return null
        return l.pick("the system command ended with code $exit", "il comando di sistema è terminato con codice $exit")
    }

    /** Etichetta se nota, altrimenti il codice stesso (ripulito) come dettaglio tecnico. */
    fun text(code: String, l: RenderLanguage): String =
        label(code, l) ?: code.technicalCode()

    private fun String.technicalCode(): String = lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9_]+"), "_")
        .trim('_')
        .take(MAX_CODE_CHARS)
        .ifBlank { "unknown" }

    private const val MAX_CODE_CHARS = 64
    private val COMMAND_EXIT = Regex("^[a-z][a-z0-9_]*_exit_([0-9]{1,3})$")
    private val PROVIDER_STATUS = Regex("^bridge_http_([1-5][0-9]{2})$")
    private val HTTP_STATUS = Regex("^http_status_([1-5][0-9]{2})$")
}
