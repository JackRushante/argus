package dev.argus.automation.vm

import dev.argus.automation.ApprovalFlowReview
import dev.argus.automation.privileged.ScreenshotLogDetail
import dev.argus.data.dao.AuditLogRecord
import dev.argus.data.entities.ActionResultEntity
import dev.argus.data.entities.ScheduledTimeAlarmEntity
import dev.argus.engine.directboot.BeforeUnlockCodes
import dev.argus.engine.model.ActionTier
import dev.argus.engine.model.ActionTypeIds
import dev.argus.engine.model.Action
import dev.argus.engine.model.AppPackages
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.ExitSpec
import dev.argus.engine.model.PhoneEvent
import dev.argus.engine.model.Trigger
import dev.argus.engine.runtime.ActionJournalOutcome
import dev.argus.engine.runtime.AuditKind
import dev.argus.engine.runtime.CallerScopeGate
import dev.argus.engine.runtime.ConfirmationCodes
import dev.argus.engine.runtime.ExecutionStatus
import dev.argus.engine.runtime.OmittedSteps
import dev.argus.engine.runtime.PauseCodes
import dev.argus.engine.runtime.ProgramInterpreter
import dev.argus.engine.runtime.SpanCodes
import dev.argus.engine.runtime.TimeSpecs
import dev.argus.engine.safety.PendingDraft
import dev.argus.engine.safety.Severity
import dev.argus.ui.model.AutomationRow
import dev.argus.ui.model.ProgramNode
import dev.argus.ui.model.RuleRender
import dev.argus.ui.model.LogOutcome
import dev.argus.ui.model.LogRow
import dev.argus.ui.model.StatusBadge
import dev.argus.ui.model.UiWarning
import dev.argus.ui.presentation.RenderLanguage
import dev.argus.ui.presentation.RuleRenderMapper
import dev.argus.ui.presentation.ValidationMessages
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

internal fun AutomationStatus.toStatusBadge(): StatusBadge = when (this) {
    AutomationStatus.PENDING_APPROVAL -> StatusBadge.PENDING_APPROVAL
    AutomationStatus.ARMED -> StatusBadge.ARMED
    AutomationStatus.DISABLED -> StatusBadge.DISABLED
    AutomationStatus.NEEDS_REVIEW -> StatusBadge.NEEDS_REVIEW
}

internal fun Automation.toAutomationRow(
    lastFiredAt: Long?,
    nowMillis: Long,
    conversationLabels: Map<String, String> = emptyMap(),
    language: RenderLanguage = RenderLanguage.system(),
    /** D5: id della bozza di modifica in attesa su questa regola (la regola resta attiva). */
    pendingEditDraftId: String? = null,
    /** Sveglia persistita della regola: da qui si legge il vero «prossimo scatto» dei ritardi relativi. */
    scheduledAlarm: ScheduledTimeAlarmEntity? = null,
    /** 0.7.2: nome delle app per package (dal telefono), per la ricerca. */
    appLabels: Map<String, String> = emptyMap(),
): AutomationRow {
    val render = RuleRenderMapper.map(this, conversationLabels, language)
    val nextFireAt = nextFireAtMillis(this, nowMillis, scheduledAlarm)
    return AutomationRow(
        id = id.value,
        name = name,
        triggerIconKey = render.triggerIconKey,
        triggerSummary = render.triggerLine.removePrefix(RuleRenderMapper.whenPrefix(language)),
        status = status.toStatusBadge(),
        enabled = status == AutomationStatus.ARMED && enabled,
        isGenerative = actions.any { it.tier == ActionTier.GENERATIVE },
        hasWarnings = status == AutomationStatus.NEEDS_REVIEW || render.privacyNote != null,
        lastFiredLabel = lastFiredAt?.let { relativeTimeLabel(it, nowMillis, language) },
        nextFireLabel = nextFireAt?.let { dayTimeLabel(it, nowMillis, language) },
        pendingEditDraftId = pendingEditDraftId,
        nextFireAtMillis = nextFireAt,
        actionSummary = render.actionSummary(),
        appNames = appNamesOf(trigger, actions, appLabels, exit),
    )
}

internal fun PendingDraft.toAutomationRow(
    review: ApprovalFlowReview?,
    conversationLabels: Map<String, String> = emptyMap(),
    language: RenderLanguage = RenderLanguage.system(),
    /** 0.7.2: nome delle app per package (dal telefono), per la ricerca. */
    appLabels: Map<String, String> = emptyMap(),
): AutomationRow {
    val render = RuleRenderMapper.mapDraft(draft, conversationLabels, language)
    return AutomationRow(
        id = id.value,
        name = draft.name,
        triggerIconKey = render.triggerIconKey,
        triggerSummary = render.triggerLine.removePrefix(RuleRenderMapper.whenPrefix(language)),
        status = StatusBadge.PENDING_APPROVAL,
        enabled = false,
        isGenerative = render.isGenerative,
        hasWarnings = integrityError != null || review?.let { reviewWarnings(it, language) }
            .orEmpty()
            .isNotEmpty(),
        lastFiredLabel = null,
        nextFireLabel = null,
        actionSummary = render.actionSummary(),
        appNames = appNamesOf(draft.trigger, draft.actions, appLabels, draft.exit),
    )
}

/**
 * 0.7.2: le azioni della regola in breve per la riga della lista, dai tipi ([RuleRender], mai dalla prosa del
 * modello): le etichette delle azioni, senza doppioni, al più tre e poi «…». Per un programma P4 le foglie.
 */
internal fun RuleRender.actionSummary(): String? {
    // Anche le azioni di fine: la ricerca della lista passa da qui.
    val labels = (actions.map { it.label }.ifEmpty { program.flatMap(::leafLabels) } + exitProgram.flatMap(::leafLabels))
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
    if (labels.isEmpty()) return null
    return labels.take(MAX_SUMMARY_ACTIONS).joinToString(", ") + if (labels.size > MAX_SUMMARY_ACTIONS) ", …" else ""
}

private const val MAX_SUMMARY_ACTIONS = 3

private fun leafLabels(node: ProgramNode): List<String> = when (node) {
    is ProgramNode.Leaf -> listOf(node.row.label)
    is ProgramNode.IfNode -> node.then.flatMap(::leafLabels) + node.orElse.flatMap(::leafLabels)
    is ProgramNode.WhileNode -> node.body.flatMap(::leafLabels)
}

/** 0.7.2: nomi delle app che la regola nomina (quelli che il telefono conosce), per la ricerca. */
internal fun appNamesOf(
    trigger: Trigger,
    actions: List<Action>,
    appLabels: Map<String, String>,
    exit: ExitSpec? = null,
): List<String> {
    if (appLabels.isEmpty()) return emptyList()
    return AppPackages.packagesToCheck(trigger, actions, exit).mapNotNull(appLabels::get).distinct()
}

internal fun reviewWarnings(
    review: ApprovalFlowReview,
    language: RenderLanguage = RenderLanguage.system(),
): List<UiWarning> {
    val render = RuleRenderMapper.mapDraft(review.draft.snapshot.draft, language = language)
    return buildList {
        render.privacyNote?.let {
            add(UiWarning(Severity.WARNING, "privacy_generative", it))
        }
        review.draft.issues.forEach { issue ->
            // B9: un testo per codice nella lingua dell'utente, mai il messaggio diagnostico italiano.
            add(UiWarning(issue.severity, issue.code, ValidationMessages.text(issue, language)))
        }
        review.conflicts.forEach { conflict ->
            val code = "conflict_${conflict.targetKey.safeCode()}"
            add(UiWarning(Severity.WARNING, code, ValidationMessages.text(code, language)))
        }
    }.distinctBy { Triple(it.severity, it.code, it.text) }
}

internal fun AuditLogRecord.toLogRow(
    actions: List<ActionResultEntity>,
    language: RenderLanguage = RenderLanguage.system(),
): LogRow {
    val outcome = if (kind == AuditKind.BLOCKED_POLICY && (detail == PauseCodes.PAUSED || detail == PauseCodes.GROUP_PAUSED)) {
        // F21: uno scatto saltato per la pausa non e' un guasto: ambra, non rosso.
        // 0.7.2: lo stesso per la pausa di un gruppo.
        LogOutcome.PARTIAL
    } else if (kind == AuditKind.SUPPRESSED_NOT_ELIGIBLE && detail in USER_PROMPT_CODES) {
        // 0.8: una conferma in attesa, annullata o scaduta, una domanda senza risposta: ambra, non un guasto.
        LogOutcome.PARTIAL
    } else {
        executionStatus.toLogOutcome(kind)
    }
    return LogRow(
        id = id.toString(),
        timeLabel = absoluteTimeLabel(atMillis, language = language),
        automationName = automationName ?: language.pick("Deleted automation", "Automazione rimossa"),
        kind = kind,
        outcome = outcome,
        // 0.8: la fine di una regola-intervallo (valori rimessi e azioni di fine) si distingue dall'inizio.
        summary = auditSummary(this, language).let { text ->
            when {
                kind == AuditKind.FIRED && detail == SpanCodes.EXIT -> language.pick("End: ", "Fine: ") + text
                // 0.8: ran before the first unlock, imported into the Log after unlock.
                kind == AuditKind.FIRED && detail == BeforeUnlockCodes.FIRED ->
                    language.pick("Before unlock: ", "Prima dello sblocco: ") + text
                else -> text
            }
        },
        expandedDetail = actions.takeIf(List<ActionResultEntity>::isNotEmpty)
            ?.map { actionDetail(it, language) },
        automationId = automationId.takeIf { automationName != null },
        isGenerative = submittedCount.orZero() > 0 || actions.any {
            it.actionType == "invoke_llm" || it.actionType == "invoke_llm_v2"
        },
    )
}

private fun Int?.orZero(): Int = this ?: 0

private fun ExecutionStatus?.toLogOutcome(kind: AuditKind): LogOutcome = when {
    kind == AuditKind.ERROR || kind == AuditKind.BLOCKED_POLICY ||
        kind == AuditKind.VALIDATION_REJECTED || kind == AuditKind.ARM_FAILED ||
        kind == AuditKind.SCHEDULING_FAILED || kind == AuditKind.ENABLE_FAILED -> LogOutcome.FAILED
    // Quarantena di sistema: la regola sparisce dalle armate, va resa visibile come problema.
    kind == AuditKind.RULE_NEEDS_REVIEW -> LogOutcome.FAILED
    // Gli altri eventi lifecycle sono transizioni riuscite, non esiti di esecuzione.
    kind == AuditKind.RULE_ARMED || kind == AuditKind.RULE_DISABLED ||
        kind == AuditKind.RULE_ENABLED || kind == AuditKind.RULE_DELETED -> LogOutcome.SUCCESS
    // 0.8: decisione del filtro chiamate, un evento informativo come il ciclo di vita.
    kind == AuditKind.CALL_SCREENED -> LogOutcome.SUCCESS
    // 0.8: the option «active before unlock» switched itself off: informative, like the lifecycle.
    kind == AuditKind.BEFORE_UNLOCK_OFF -> LogOutcome.SUCCESS
    this == ExecutionStatus.PARTIAL -> LogOutcome.PARTIAL
    this == ExecutionStatus.DEFERRED -> LogOutcome.DEFERRED
    // Risposta AI bloccata dal budget: non e' un successo, e' un avviso (ambra).
    this == ExecutionStatus.SUPPRESSED_BUDGET -> LogOutcome.PARTIAL
    this in setOf(
        ExecutionStatus.FAILED,
        ExecutionStatus.CANCELLED,
        ExecutionStatus.INTERRUPTED,
    ) -> LogOutcome.FAILED
    this in setOf(ExecutionStatus.RUNNING, ExecutionStatus.SUBMITTED) -> LogOutcome.SUBMITTED
    else -> LogOutcome.SUCCESS
}

private fun auditSummary(record: AuditLogRecord, l: RenderLanguage): String = when (record.kind) {
    AuditKind.FIRED -> {
        val succeeded = record.succeededCount ?: 0
        val failed = record.failedCount ?: 0
        val submitted = record.submittedCount ?: 0
        val deferred = record.deferredCount ?: 0
        val total = succeeded + failed + submitted + deferred
        when (record.executionStatus) {
            ExecutionStatus.RUNNING -> l.pick("execution in progress", "esecuzione in corso")
            ExecutionStatus.SUBMITTED -> l.pick(
                "$submitted/$total actions queued",
                "$submitted/$total azioni accodate",
            )
            ExecutionStatus.DEFERRED -> l.pick(
                "$deferred/$total replies to deliver manually",
                "$deferred/$total risposte da inviare manualmente",
            )
            ExecutionStatus.SUCCEEDED -> l.pick(
                "$succeeded/$total actions succeeded",
                "$succeeded/$total azioni riuscite",
            )
            ExecutionStatus.PARTIAL -> l.pick(
                "$succeeded/$total actions succeeded · $failed failed",
                "$succeeded/$total azioni riuscite · $failed fallite",
            )
            ExecutionStatus.FAILED -> l.pick(
                "execution failed · $failed/$total actions failed",
                "esecuzione fallita · $failed/$total azioni fallite",
            )
            ExecutionStatus.CANCELLED -> l.pick("execution cancelled", "esecuzione annullata")
            ExecutionStatus.INTERRUPTED -> l.pick(
                "execution interrupted by the system",
                "esecuzione interrotta dal sistema",
            )
            ExecutionStatus.SUPPRESSED_COOLDOWN -> l.pick(
                "suppressed by cooldown",
                "soppressa dal cooldown",
            )
            ExecutionStatus.SUPPRESSED_BUDGET -> l.pick(
                "blocked by the LLM budget",
                "bloccata dal budget LLM",
            )
            ExecutionStatus.SUPPRESSED_NOT_ELIGIBLE -> l.pick(
                "rule is no longer eligible",
                "regola non più idonea",
            )
            null -> l.pick("execution recorded", "esecuzione registrata")
        }
    }
    AuditKind.SUPPRESSED_DUPLICATE -> l.pick("duplicate event ignored", "evento duplicato ignorato")
    AuditKind.SUPPRESSED_COOLDOWN -> l.pick("suppressed by cooldown", "soppressa dal cooldown")
    AuditKind.SUPPRESSED_BUDGET -> if (record.detail.startsWith("unpriced_model:")) {
        l.pick(
            "blocked: the selected model has no catalog price",
            "bloccata: il modello selezionato non ha un prezzo nel catalogo",
        )
    } else {
        l.pick("blocked by the LLM budget", "bloccata dal budget LLM")
    }
    // 0.8: conferme e domande senza risposta hanno il loro codice chiuso, non sono un guasto.
    AuditKind.SUPPRESSED_NOT_ELIGIBLE -> if (record.detail in USER_PROMPT_CODES) {
        LogReasonLabels.text(record.detail, l).replaceFirstChar { it.uppercase() }
    } else {
        l.pick(
            "rule is no longer eligible",
            "regola non più idonea",
        )
    }
    AuditKind.CONDITIONS_NOT_MET -> when (record.detail) {
        "condition_state_unavailable" -> l.pick(
            "required state unavailable",
            "stato necessario non disponibile",
        )
        // 0.8: `screen_call` «solo chi non è nei contatti»: la regola non vale per questa chiamata.
        CallerScopeGate.KNOWN_CALLER, CallerScopeGate.CALLER_UNVERIFIED ->
            LogReasonLabels.text(record.detail, l).replaceFirstChar { it.uppercase() }
        else -> l.pick("conditions not met", "condizioni non soddisfatte")
    }
    AuditKind.BLOCKED_POLICY -> when (record.detail) {
        "stale_trigger_registration" -> l.pick(
            "registration is no longer approved",
            "registrazione non più approvata",
        )
        PauseCodes.PAUSED -> l.pick(
            "skipped: automations are paused",
            "saltata: automazioni in pausa",
        )
        // 0.7.2: il nome dell'etichetta non è nel Log (testo dell'utente): si dice solo che è il gruppo.
        PauseCodes.GROUP_PAUSED -> l.pick(
            "skipped: its label group is paused",
            "saltata: gruppo in pausa",
        )
        else -> l.pick(
            "blocked by policy (${LogReasonLabels.text(record.detail, l)})",
            "bloccata dalla policy (${LogReasonLabels.text(record.detail, l)})",
        )
    }
    AuditKind.ERROR -> l.pick(
        "execution error (${LogReasonLabels.text(record.detail, l)})",
        "errore di esecuzione (${LogReasonLabels.text(record.detail, l)})",
    )
    AuditKind.VALIDATION_REJECTED -> l.pick(
        "Validation rejected: ${record.detail.validationReasons(l)}",
        "Validazione rifiutata: ${record.detail.validationReasons(l)}",
    )
    AuditKind.ARM_FAILED -> l.pick(
        "Activation failed: ${LogReasonLabels.text(record.detail, l)}",
        "Attivazione fallita: ${LogReasonLabels.text(record.detail, l)}",
    )
    AuditKind.SCHEDULING_FAILED -> l.pick(
        "Scheduling failed: ${LogReasonLabels.text(record.detail, l)}",
        "Pianificazione non riuscita: ${LogReasonLabels.text(record.detail, l)}",
    )
    AuditKind.ENABLE_FAILED -> l.pick(
        "Enable failed: ${LogReasonLabels.text(record.detail, l)}",
        "Abilitazione non riuscita: ${LogReasonLabels.text(record.detail, l)}",
    )
    // Lifecycle riuscito (task #31-B): chi/quando mette e toglie una regola.
    AuditKind.RULE_ARMED -> l.pick("Rule armed", "Regola armata")
    AuditKind.RULE_DISABLED -> when (record.detail) {
        "user" -> l.pick("Rule disabled by the user", "Regola disabilitata dall'utente")
        "one_shot_consumed" -> l.pick(
            "Rule disabled: one-shot consumed",
            "Regola disabilitata: one-shot consumata",
        )
        "expired" -> l.pick("Rule disabled: expired", "Regola disabilitata: scadenza passata")
        else -> l.pick("Rule disabled", "Regola disabilitata")
    }
    AuditKind.RULE_ENABLED -> l.pick("Rule re-enabled", "Regola riabilitata")
    AuditKind.RULE_DELETED -> l.pick("Rule deleted", "Regola eliminata")
    AuditKind.RULE_NEEDS_REVIEW -> l.pick(
        "Rule needs review (${record.detail.safeDiagnostic()})",
        "Regola da rivedere (${record.detail.safeDiagnostic()})",
    )
    // 0.8: decisione del filtro chiamate, presa prima dello squillo (il numero non è nel Log).
    AuditKind.CALL_SCREENED -> when (record.detail) {
        "screen_call_rejected" -> l.pick("Incoming call rejected", "Chiamata in arrivo rifiutata")
        "screen_call_silenced" -> l.pick("Incoming call silenced", "Chiamata in arrivo silenziata")
        "screen_call_failed_open" -> l.pick(
            "Call screening could not decide in time: the call rang",
            "Il filtro chiamate non ha deciso in tempo: la chiamata ha squillato",
        )
        else -> l.pick("Incoming call screened", "Chiamata in arrivo filtrata")
    }
    // 0.8: the option «active before unlock» switched itself off.
    AuditKind.BEFORE_UNLOCK_OFF -> when (record.detail) {
        BeforeUnlockCodes.OFF_RULE_CHANGED -> l.pick(
            "Before unlock: option switched off, the rule changed",
            "Prima dello sblocco: opzione spenta, la regola è cambiata",
        )
        BeforeUnlockCodes.OFF_NOT_QUALIFYING -> l.pick(
            "Before unlock: option switched off, the rule no longer qualifies",
            "Prima dello sblocco: opzione spenta, la regola non è più ammessa",
        )
        else -> l.pick("Before unlock: option switched off", "Prima dello sblocco: opzione spenta")
    }
}

/** 0.8: codici chiusi di «chiedimi prima» e delle domande senza risposta (audit SUPPRESSED_NOT_ELIGIBLE). */
private val USER_PROMPT_CODES =
    ConfirmationCodes.ALL + ProgramInterpreter.ASK_TIMEOUT + ProgramInterpreter.ASK_RESUME_STALE

/** Codice con cui la lane chiude un evento già accorpato in una raffica (D8). */
private const val COALESCED_REPLY_CODE = "coalesced"

private fun actionDetail(action: ActionResultEntity, l: RenderLanguage): String {
    // Riga di riepilogo dei cicli lunghi (B27): nessun path ne' esito, solo quanti passaggi mancano.
    if (action.actionType == OmittedSteps.ACTION_TYPE) {
        OmittedSteps.countFrom(action.errorCode)?.let { count ->
            return if (count == 1) {
                l.pick("1 repeated step not recorded", "1 passaggio ripetuto non registrato")
            } else {
                l.pick("$count repeated steps not recorded", "$count passaggi ripetuti non registrati")
            }
        }
    }
    val outcome = when (action.outcome) {
        ActionJournalOutcome.SUCCEEDED -> "ok"
        ActionJournalOutcome.SUBMITTED -> l.pick("queued", "accodata")
        ActionJournalOutcome.DEFERRED -> l.pick("deferred", "differita")
        ActionJournalOutcome.FAILED -> l.pick("failed", "fallita")
    }
    val code = action.errorCode
    val error = when (code) {
        null -> ""
        // D8: messaggio accorpato nella risposta unica della raffica, nessuna seconda generazione.
        COALESCED_REPLY_CODE -> l.pick(" · merged into one reply", " · unito in un'unica risposta")
        else -> {
            // 0.7.0: uno screenshot riuscito porta il nome del file salvato (data e ora, nessun dato della regola).
            val savedAs = ScreenshotLogDetail.displayPath(code)
                .takeIf { action.outcome == ActionJournalOutcome.SUCCEEDED }
            " · ${savedAs ?: LogReasonLabels.text(code, l)}"
        }
    }
    val path = action.actionPath.ifBlank { (action.actionIndex + 1).toString() }
    return "$path. ${actionTypeLabel(action.actionType, l)} → $outcome$error"
}

private fun actionTypeLabel(type: String, l: RenderLanguage): String = when (type) {
    ActionTypeIds.SET_WIFI -> l.pick("Set Wi-Fi", "Imposta Wi-Fi")
    ActionTypeIds.SET_BLUETOOTH -> l.pick("Set Bluetooth", "Imposta Bluetooth")
    ActionTypeIds.SET_DND -> l.pick("Set Do Not Disturb", "Imposta Non disturbare")
    ActionTypeIds.SET_RINGER -> l.pick("Set ringer", "Imposta suoneria")
    ActionTypeIds.LAUNCH_APP -> l.pick("Launch app", "Apri app")
    ActionTypeIds.OPEN_URL -> l.pick("Open URL", "Apri URL")
    ActionTypeIds.SHOW_NOTIFICATION -> l.pick("Show notification", "Mostra notifica")
    ActionTypeIds.TAP -> l.pick("Tap screen", "Tocco schermo")
    ActionTypeIds.INPUT_TEXT -> l.pick("Enter text", "Inserisci testo")
    ActionTypeIds.WHATSAPP_REPLY -> l.pick("WhatsApp reply", "Risposta WhatsApp")
    ActionTypeIds.RUN_SHELL -> l.pick("Run shell command", "Esegui comando shell")
    ActionTypeIds.COPY_TO_CLIPBOARD -> l.pick("Copy to clipboard", "Copia negli appunti")
    ActionTypeIds.COPY_TEXT -> l.pick("Copy text to clipboard", "Copia testo negli appunti")
    ActionTypeIds.SET_MOBILE_DATA -> l.pick("Set mobile data", "Imposta dati mobili")
    ActionTypeIds.SET_ALARM -> l.pick("Set alarm", "Imposta sveglia")
    ActionTypeIds.SET_TIMER -> l.pick("Set timer", "Imposta timer")
    ActionTypeIds.SET_VOLUME -> l.pick("Set volume", "Imposta volume")
    ActionTypeIds.SET_FLASHLIGHT -> l.pick("Set flashlight", "Imposta torcia")
    ActionTypeIds.SET_DARK_MODE -> l.pick("Set dark mode", "Imposta modalità scura")
    ActionTypeIds.OPEN_SETTINGS_SCREEN -> l.pick("Open Settings", "Apri Impostazioni")
    ActionTypeIds.VIBRATE -> l.pick("Vibrate", "Vibrazione")
    ActionTypeIds.WAIT -> l.pick("Wait", "Attesa")
    ActionTypeIds.WRITE_SETTING -> l.pick("Write setting", "Scrivi impostazione")
    ActionTypeIds.INVOKE_LLM,
    ActionTypeIds.INVOKE_LLM_V2,
    -> l.pick("AI generation", "Generazione AI")
    ActionTypeIds.IF -> l.pick("Conditional block", "Blocco condizionale")
    ActionTypeIds.WHILE -> l.pick("Repeat block", "Blocco ripetuto")
    ActionTypeIds.SPEAK -> l.pick("Speak aloud", "Leggi ad alta voce")
    ActionTypeIds.MEDIA_CONTROL -> l.pick("Media key", "Tasto multimediale")
    ActionTypeIds.SET_BRIGHTNESS -> l.pick("Set screen brightness", "Imposta luminosità schermo")
    ActionTypeIds.SET_ROTATION -> l.pick("Set auto-rotate", "Imposta rotazione automatica")
    ActionTypeIds.HTTP_REQUEST -> l.pick("HTTP request", "Richiesta HTTP")
    ActionTypeIds.APP_CONTROL -> l.pick("App control", "Controllo app")
    ActionTypeIds.SET_AIRPLANE -> l.pick("Set airplane mode", "Imposta modalità aereo")
    ActionTypeIds.SET_LOCATION -> l.pick("Set location", "Imposta posizione")
    ActionTypeIds.SET_NFC -> l.pick("Set NFC", "Imposta NFC")
    ActionTypeIds.SET_BATTERY_SAVER -> l.pick("Set battery saver", "Imposta risparmio energetico")
    ActionTypeIds.LOCK_SCREEN -> l.pick("Lock screen", "Blocca schermo")
    ActionTypeIds.SCREENSHOT -> l.pick("Screen capture", "Cattura schermata")
    ActionTypeIds.APP_PERMISSION -> l.pick("App permission", "Permesso app")
    ActionTypeIds.UI_STEPS -> l.pick("Steps on the screen", "Passi sullo schermo")
    // 0.8 scaffold: azioni nuove (spente finché il loro FeatureGate è off).
    ActionTypeIds.ASK -> l.pick("Ask", "Domanda")
    ActionTypeIds.SET_STORED -> l.pick("Set stored value", "Imposta valore conservato")
    ActionTypeIds.SET_USER_MODE -> l.pick("Set mode", "Imposta modalità")
    ActionTypeIds.NOTIFICATION_REPLY -> l.pick("Notification reply", "Risposta alla notifica")
    ActionTypeIds.NOTIFICATION_ACTION -> l.pick("Notification action", "Azione sulla notifica")
    ActionTypeIds.SEND_SMS -> l.pick("Send SMS", "Invia SMS")
    ActionTypeIds.CALL_NUMBER -> l.pick("Phone call", "Chiamata")
    ActionTypeIds.SEND_INTENT -> l.pick("Send intent", "Invia intent")
    ActionTypeIds.SCREEN_CALL -> l.pick("Screen call", "Filtro chiamata")
    else -> type.replace('_', ' ')
}

internal fun relativeTimeLabel(
    atMillis: Long,
    nowMillis: Long,
    language: RenderLanguage = RenderLanguage.system(),
): String {
    val elapsed = (nowMillis - atMillis).coerceAtLeast(0)
    return when {
        elapsed < 60_000 -> language.pick("now", "ora")
        elapsed < 3_600_000 -> language.pick(
            "${elapsed / 60_000} min ago",
            "${elapsed / 60_000} min fa",
        )
        elapsed < 86_400_000 -> language.pick(
            "${elapsed / 3_600_000} h ago",
            "${elapsed / 3_600_000} h fa",
        )
        else -> absoluteTimeLabel(atMillis, language = language)
    }
}

internal fun absoluteTimeLabel(
    atMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
    language: RenderLanguage = RenderLanguage.system(),
): String {
    val zone = ZoneId.systemDefault()
    val value = Instant.ofEpochMilli(atMillis).atZone(zone)
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val day = value.toLocalDate()
    val prefix = when {
        day == today -> language.pick("today", "oggi")
        day == today.minusDays(1) -> language.pick("yesterday", "ieri")
        else -> day.format(DAY_FORMAT)
    }
    return "$prefix ${value.format(TIME_FORMAT)}"
}

/**
 * Istante (epoch ms) del prossimo scatto di una regola a orario armata, o `null`. La lista ne ricava
 * l'etichetta («oggi 23:00») e il riepilogo in testa lo usa per ordinare «Prossimo scatto».
 */
private fun nextFireAtMillis(
    automation: Automation,
    nowMillis: Long,
    scheduledAlarm: ScheduledTimeAlarmEntity?,
): Long? {
    if (automation.status != AutomationStatus.ARMED || !automation.enabled) return null
    val trigger = automation.trigger as? Trigger.Time ?: return null
    val next = if (trigger.afterMs != null) {
        // «Tra N ore» e' ancorato all'arm, non a «adesso»: now + N sarebbe sempre sbagliato. Vale
        // solo l'istante gia' programmato (stato persistito della sveglia della revisione corrente);
        // senza, meglio nessuna etichetta che un orario inventato.
        scheduledAlarm
            ?.takeIf { it.approvalFingerprint == automation.approvalFingerprint?.value }
            ?.eventAtMillis
            ?.takeIf { it > nowMillis }
            ?.let(Instant::ofEpochMilli)
            ?: return null
    } else {
        runCatching { TimeSpecs.nextFire(trigger, Instant.ofEpochMilli(nowMillis)) }.getOrNull()
            ?: return null
    }
    return next.toEpochMilli()
}

/**
 * «oggi 09:00», «domani 09:00», «ieri 09:00» o «27/10 09:00»: il formato del prossimo scatto nella
 * lista, condiviso con la diagnosi del Dettaglio (che mostra anche una sveglia in ritardo).
 */
internal fun dayTimeLabel(atMillis: Long, nowMillis: Long, language: RenderLanguage): String {
    val zone = ZoneId.systemDefault()
    val value = Instant.ofEpochMilli(atMillis).atZone(zone)
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val day = when (ChronoUnit.DAYS.between(today, value.toLocalDate())) {
        -1L -> language.pick("yesterday", "ieri")
        0L -> language.pick("today", "oggi")
        1L -> language.pick("tomorrow", "domani")
        else -> value.toLocalDate().format(DAY_FORMAT)
    }
    return "$day ${value.format(TIME_FORMAT)}"
}

private fun String.safeCode(): String = lowercase(Locale.ROOT)
    .replace(Regex("[^a-z0-9_]+"), "_")
    .trim('_')
    .take(48)
    .ifBlank { "unknown" }

private fun String.safeDiagnostic(): String = safeCode().replace('_', ' ')

/** VALIDATION_REJECTED è il join dei code: ognuno diventa il suo testo localizzato (B9). */
private fun String.validationReasons(language: RenderLanguage): String =
    ValidationMessages.textList(this, language)
        .ifBlank { language.pick("unknown reason", "motivo sconosciuto") }

private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ITALIAN)
private val DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM", Locale.ITALIAN)

/** Da Android 17 il sistema può consegnare alle app gli SMS con un codice solo dopo tre ore. */
private const val SMS_CODE_DELAY_SDK = 37

/** L'avviso del Dettaglio per le regole che aspettano un SMS, all'inizio o alla fine. */
internal fun smsCodeDelayWarning(triggers: List<Trigger>, sdkInt: Int, language: RenderLanguage): UiWarning? {
    if (sdkInt < SMS_CODE_DELAY_SDK) return null
    if (triggers.none { it is Trigger.PhoneState && it.event == PhoneEvent.SMS_RECEIVED }) return null
    return UiWarning(
        Severity.WARNING,
        "sms_code_delay",
        language.pick(
            "On Android 17 some SMS with a code (OTP) reach apps only three hours later: for those this rule runs late.",
            "Su Android 17 alcuni SMS con un codice (OTP) arrivano alle app solo dopo tre ore: per quelli la regola scatta in ritardo.",
        ),
    )
}
