package dev.argus.automation.vm

import dev.argus.engine.model.allTriggers
import dev.argus.engine.model.rewriteParts
import dev.argus.engine.model.ClipboardExtract
import android.os.Build
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.argus.automation.AndroidCapabilityProbe
import dev.argus.automation.ApprovalFlow
import dev.argus.automation.AutomationEnablementCoordinator
import dev.argus.automation.BlockCause
import dev.argus.automation.EnablementResult
import dev.argus.automation.FlowArmResult
import dev.argus.automation.nfc.NfcTagReadResult
import dev.argus.automation.LogRetentionStore
import dev.argus.automation.ReconcileReason
import dev.argus.automation.RenderLanguageSource
import dev.argus.automation.TimeAlarmRuntime
import dev.argus.automation.connectivity.ConnectivityTriggerRuntime
import dev.argus.automation.di.ApplicationScope
import dev.argus.automation.apps.EmptyInstalledAppCatalog
import dev.argus.automation.apps.InstalledAppCatalog
import dev.argus.automation.directboot.BeforeUnlockOptInStore
import dev.argus.automation.directboot.NoBeforeUnlockOptIns
import dev.argus.automation.labels.LabelsSnapshot
import dev.argus.engine.directboot.DirectBootCopy
import dev.argus.engine.directboot.DirectBootPolicy
import dev.argus.ui.model.BeforeUnlockUi
import dev.argus.automation.labels.NoRuleLabelDirectory
import dev.argus.automation.labels.RuleLabelDirectory
import dev.argus.data.LabelAddResult
import dev.argus.automation.manual.AddToHomeResult
import dev.argus.automation.manual.ManualEntryService
import dev.argus.automation.manual.ManualRuleCatalog
import dev.argus.automation.manual.ManualRunResult
import dev.argus.automation.geofence.GeofenceStateStore
import dev.argus.automation.geofence.GeofenceTriggerRuntime
import dev.argus.automation.geofence.PersistedGeofenceRegistration
import dev.argus.automation.sensor.SensorTriggerRuntime
import dev.argus.data.ArgusDatabase
import dev.argus.data.backup.RuleSharing
import dev.argus.data.backup.RulesBackupFormat
import dev.argus.data.backup.isBackupExportable
import dev.argus.data.dao.AuditLogRecord
import dev.argus.engine.brain.ContactWhitelistStore
import dev.argus.data.entities.ActionResultEntity
import dev.argus.data.entities.ScheduledTimeAlarmEntity
import dev.argus.engine.model.Action
import dev.argus.engine.model.ActionTier
import dev.argus.engine.model.AppPackages
import dev.argus.engine.model.ExitSpec
import dev.argus.engine.model.flattened
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationDraft
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.AUTOMATION_SCHEMA_VERSION_P4
import dev.argus.engine.model.AutomationSchema
import dev.argus.engine.runtime.ProgramInterpreter
import dev.argus.engine.model.CapabilityRequirements
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.StateQueryFamily
import dev.argus.engine.model.StateValueType
import dev.argus.engine.model.Trigger
import dev.argus.engine.model.toDraft
import dev.argus.engine.runtime.ActiveSpan
import dev.argus.engine.runtime.AuditEvent
import dev.argus.engine.runtime.AuditKind
import dev.argus.engine.runtime.AuditSink
import dev.argus.engine.runtime.SpanStore
import dev.argus.engine.runtime.AutomationStore
import dev.argus.engine.safety.DraftDeleteResult
import dev.argus.engine.safety.DraftId
import dev.argus.engine.safety.DraftWriteResult
import dev.argus.engine.safety.NewDraft
import dev.argus.engine.safety.DraftRepository
import dev.argus.engine.safety.PendingDraft
import dev.argus.engine.safety.Severity
import dev.argus.shizuku.RootAccess
import dev.argus.shizuku.RootState
import dev.argus.shizuku.ShizukuGateway
import dev.argus.shizuku.ShizukuGatewayStatus
import dev.argus.ui.model.AppChoiceUi
import dev.argus.ui.model.AppInfoUi
import dev.argus.ui.model.AutomationDetailState
import dev.argus.ui.model.ManualEntryUi
import dev.argus.ui.model.RuleDiagnosisUi
import dev.argus.ui.model.RuleLabelUi
import dev.argus.ui.model.RuleLabelsUi
import dev.argus.ui.model.RuleShareText
import dev.argus.ui.model.RuleShareUi
import dev.argus.ui.model.RuleStatsUi
import dev.argus.ui.model.StatusBadge
import dev.argus.ui.model.UiWarning
import dev.argus.ui.presentation.RuleRenderDiff
import dev.argus.ui.presentation.RuleRenderMapper
import dev.argus.ui.presentation.RenderLanguage
import dev.argus.ui.presentation.ValidationMessages
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

data class DetailViewState(
    val detail: AutomationDetailState? = null,
    val automationId: String? = null,
    val loading: Boolean = true,
    val missing: Boolean = false,
)

sealed interface DetailEvent {
    data class Close(val message: String) : DetailEvent
    data class Message(val text: String) : DetailEvent
    /** 0.7.0: «Cambia app» su una regola armata ha creato (o ritrovato) la bozza di modifica: apri la sua approvazione. */
    data class OpenDetail(val id: String) : DetailEvent
    data class OpenChat(
        val prompt: String,
        val automationId: String?,
        val automationFingerprint: ApprovalFingerprint?,
        val draftId: String?,
        val draftRevision: Long?,
        val baseDraft: AutomationDraft?,
    ) : DetailEvent
}

private data class DetailSources(
    val draft: PendingDraft?,
    val automation: Automation?,
    val log: List<AuditLogRecord>,
    val actionsByExecution: Map<String, List<ActionResultEntity>>,
    val conversationLabels: Map<String, String>,
    val language: RenderLanguage,
    val diagnosis: DiagnosisSnapshot? = null,
    /** F10: statistiche di scatto della regola (7 e 30 giorni); null per le bozze. */
    val stats: RuleStatsUi? = null,
)

/**
 * Ciò che «Perché non è scattata?» ha letto dal dispositivo, una volta, quando l'utente ha aperto la
 * sezione. Si tengono solo gli input: il testo si costruisce nel flow dello stato insieme alla
 * lingua, così segue il cambio di lingua. Vale per la revisione ([fingerprint]) che ha letto.
 */
private data class DiagnosisSnapshot(
    val automationId: AutomationId,
    val fingerprint: ApprovalFingerprint?,
    val blockCauses: Map<String, BlockCause>,
    val alarm: ScheduledTimeAlarmEntity?,
    val geofence: PersistedGeofenceRegistration?,
    val checkedAtMillis: Long,
    /** 0.8: l'intervallo in corso della regola, se ce n'è uno. */
    val span: ActiveSpan? = null,
)

private data class DetailTarget(
    val draft: PendingDraft?,
    val automation: Automation?,
    val conversationLabels: Map<String, String>,
    val language: RenderLanguage,
) {
    val automationId: String? = (automation?.id ?: draft?.automationId)?.value
}

/**
 * Le regex «da 4 a 8 cifre» dei vecchi modelli e prompt per i codici. La graffa finale ha la sua `\`: Android rifiuta
 * una graffa sciolta, la JVM dei test la accetta (`AndroidRegexSyntaxTest`).
 */
private val DIGIT_CODE_REGEX = Regex("""(\[0-9]|\\d)\{[4-8](,[4-8]?)?\}""")

@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class)
class AutomationDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val store: AutomationStore,
    private val drafts: DraftRepository,
    private val approvals: ApprovalFlow,
    private val enablement: AutomationEnablementCoordinator,
    private val scheduler: TimeAlarmRuntime,
    private val database: ArgusDatabase,
    private val whitelist: ContactWhitelistStore,
    private val connectivity: ConnectivityTriggerRuntime,
    private val geofence: GeofenceTriggerRuntime,
    private val sensor: SensorTriggerRuntime,
    private val probe: AndroidCapabilityProbe,
    private val geofenceState: GeofenceStateStore,
    private val audit: AuditSink,
    private val languageSource: RenderLanguageSource,
    /** F10: giorni di conservazione del Log; limitano la finestra lunga delle statistiche. */
    private val retention: LogRetentionStore,
    /** F8: avvio manuale (Esegui ora, scorciatoia Home, riquadro delle impostazioni rapide). */
    private val manual: ManualEntryService,
    /**
     * B31: scope dei lavori che devono finire anche se l'utente esce dalla schermata (l'arm lo
     * usa); nel ViewModel resta solo l'attesa del risultato.
     */
    @ApplicationScope private val applicationScope: CoroutineScope,
    /** 0.7.0: stato di Shizuku per il banner salute del Dettaglio. `null` solo nei test che non lo provano. */
    shizuku: ShizukuGateway? = null,
    /** 0.7.0: con root attivo le regole «solo Shizuku» funzionano, quindi il banner non va mostrato. */
    rootAccess: RootAccess? = null,
    @ApplicationContext private val context: Context? = null,
    /** 0.7.0: nomi delle app, app installate per «Cambia app». Resta sul telefono. */
    private val appCatalog: InstalledAppCatalog = EmptyInstalledAppCatalog,
    /** 0.7.2: etichette della regola (organizzazione: mai una nuova approvazione). */
    private val ruleLabels: RuleLabelDirectory = NoRuleLabelDirectory,
    /** 0.7.2: testi e file di «Condividi». `null` solo nei test che non lo provano: «Condividi» non compare. */
    private val sharing: RuleSharing? = null,
    /** 0.8: regole-intervallo in corso, per «Perché non è scattata?». `null` nei test che non lo provano. */
    private val spans: SpanStore? = null,
    /** 0.8: «Attiva anche prima dello sblocco» (organisation: never a new approval). */
    private val beforeUnlock: BeforeUnlockOptInStore = NoBeforeUnlockOptIns,
) : ViewModel() {
    private val routeId = requireNotNull(savedStateHandle.get<String>("id")) {
        "Dettaglio senza id"
    }
    private val mutableState = MutableStateFlow(DetailViewState())
    val state: StateFlow<DetailViewState> = mutableState.asStateFlow()
    /** Un canale, non un flusso condiviso: la chiusura aspetta la schermata anche durante una rotazione. */
    private val mutableEvents = Channel<DetailEvent>(Channel.BUFFERED)
    val events = mutableEvents.receiveAsFlow()

    /**
     * Lingua al momento (messaggi ed errori prodotti dalle azioni). Lo stato dello schermo non la
     * legge da qui: la riceve dal flow ([RenderLanguageSource.language]) così si rigenera al
     * cambio di lingua del telefono.
     */
    private val language: RenderLanguage get() = languageSource.current

    /**
     * Bozza e regola che l'utente STA VEDENDO: si aggiornano solo insieme a [mutableState], dopo che
     * lo stato è stato davvero costruito. Una revisione N+1 che arriva durante una review lenta non
     * è ancora sullo schermo: arma/rifiuta/modifica devono agire sulla N mostrata (che risulterà
     * Stale), mai su una revisione che l'utente non ha visto (S3).
     */
    @Volatile
    private var displayedDraft: PendingDraft? = null
    @Volatile
    private var displayedAutomation: Automation? = null

    /** B26: vero finché arma/rifiuta/elimina è in corso (e dopo un Close, fino alla chiusura). */
    private val actionInFlight = AtomicBoolean(false)

    /** 0.7.0: ultimo stato di Shizuku (o root) osservato; `null` finché non è noto. */
    @Volatile
    private var shizukuStatus: ShizukuGatewayStatus? = null
    private val healthSources: kotlinx.coroutines.flow.Flow<ShizukuGatewayStatus>? = when {
        shizuku == null -> null
        rootAccess == null -> shizuku.observeStatus()
        else -> combine(shizuku.observeStatus(), rootAccess.observeState()) { status, root ->
            if (root == RootState.ACTIVE) ShizukuGatewayStatus.AUTHORIZED else status
        }
    }

    /** 0.7.0: elenco di «Cambia app»; `null` = non ancora caricato. Si azzera alla chiusura della schermata. */
    private val appChoices = MutableStateFlow<List<AppChoiceUi>?>(null)

    /** 0.7.2: il foglio «Condividi regola» aperto (i due testi), `null` = chiuso. Solo in memoria. */
    private val shareTexts = MutableStateFlow<RuleShareUi?>(null)

    /** Ultima diagnosi chiesta («Perché non è scattata?»); null finché l'utente non la apre. */
    private val diagnosisInputs = MutableStateFlow<DiagnosisSnapshot?>(null)

    /** 0.7.2: etichette per regola e gruppi in pausa, dall'ultima emissione della directory. */
    private val labelSnapshot = MutableStateFlow(LabelsSnapshot())
    private var diagnosisJob: Job? = null

    init {
        // 0.7.0: la salute del sistema cambia fuori dal flusso della regola: si aggiorna solo il banner.
        healthSources?.let { source ->
            viewModelScope.launch {
                source.collect { status ->
                    shizukuStatus = status
                    mutableState.update { it.withLiveExtras() }
                }
            }
        }
        // 0.7.2: etichette e gruppi in pausa cambiano fuori dal flusso della regola: si aggiornano solo
        // la riga «Etichette» e la pausa dell'avvio manuale.
        viewModelScope.launch {
            ruleLabels.snapshot
                .catch { error -> if (error is CancellationException) throw error }
                .collect { snapshot ->
                    labelSnapshot.value = snapshot
                    mutableState.update { it.withLiveExtras() }
                }
        }
        // 0.8: the option «active before unlock» changes outside the rule's flow: only its card is refreshed.
        viewModelScope.launch {
            beforeUnlock.optIns.collect { mutableState.update { it.withLiveExtras() } }
        }
        // F8/F21: la pausa e il riquadro scelto cambiano fuori dal flusso della regola: si aggiorna
        // solo la parte "avvio manuale" dello stato mostrato, senza rifare il resto.
        viewModelScope.launch {
            combine(manual.paused, manual.tileRuleId) { paused, tileRule -> paused to tileRule }
                .collect { (paused, tileRule) ->
                    mutableState.update { current ->
                        val detail = current.detail
                        val entry = detail?.manual
                        if (detail == null || entry == null) {
                            current
                        } else {
                            current.copy(
                                detail = detail.copy(
                                    manual = entry.copy(
                                        // 0.7.2: anche la pausa di un gruppo (etichetta) della regola ferma l'avvio manuale.
                                        paused = paused || labelSnapshot.value.isRulePaused(detail.id),
                                        isTileRule = tileRule == detail.id,
                                    ),
                                ),
                            )
                        }
                    }
                }
        }
        viewModelScope.launch {
            combine(
                drafts.observeAll(),
                store.observeAll(),
                whitelist.observeAll(),
                languageSource.language,
            ) { pending, automations, contacts, renderLanguage ->
                val automationByRoute = automations.firstOrNull { it.id.value == routeId }
                // D5: una regola armata/disattivata resta la verità del proprio dettaglio anche con una
                // modifica in attesa (la regola continua a scattare); la bozza si apre dal suo id.
                // Solo una regola in revisione "legacy" (PENDING_APPROVAL) apre direttamente la bozza.
                val draft = pending.firstOrNull { it.id.value == routeId }
                    ?: pending.firstOrNull { snapshot ->
                        snapshot.automationId.value == routeId &&
                            automationByRoute?.status.let {
                                it != AutomationStatus.ARMED && it != AutomationStatus.DISABLED
                            }
                    }
                val automation = automationByRoute
                    ?: draft?.let { snapshot ->
                        automations.firstOrNull { it.id == snapshot.automationId }
                    }
                DetailTarget(
                    draft,
                    automation,
                    contacts.associate { it.id to it.displayName },
                    renderLanguage,
                )
            }.flatMapLatest { target ->
                val automationId = target.automationId
                    ?: return@flatMapLatest flowOf(
                        DetailSources(
                            target.draft,
                            target.automation,
                            emptyList(),
                            emptyMap(),
                            target.conversationLabels,
                            target.language,
                        ),
                    )
                // F10: le finestre di 7 e 30 giorni partono da quando la sezione si apre; ogni nuovo scatto
                // riemette il conteggio, senza ricalcolare le soglie.
                val (since7, since30) = statsWindowStarts(System.currentTimeMillis())
                combine(
                    database.auditDao().observeLogForAutomation(
                        automationId,
                        RECENT_LOG_SCAN_LIMIT,
                    ),
                    database.executionJournalDao().observeRecentActionsForAutomation(
                        automationId,
                        RECENT_LOG_SCAN_LIMIT,
                    ),
                    diagnosisInputs,
                    database.executionJournalDao().observeRuleFireStats(automationId, since7, since30),
                    retention.days,
                ) { log, actions, diagnosis, fireStats, retentionDays ->
                    DetailSources(
                        target.draft,
                        target.automation,
                        log,
                        actions.groupBy { it.executionId },
                        target.conversationLabels,
                        target.language,
                        diagnosis,
                        stats = fireStats.toRuleStatsUi(retentionDays),
                    )
                }
            }.collectLatest { sources ->
                val next = when {
                    sources.draft != null -> draftState(
                        sources.draft,
                        sources.log,
                        sources.actionsByExecution,
                        sources.conversationLabels,
                        sources.language,
                        approved = sources.automation,
                    )
                    sources.automation != null -> automationState(
                        sources.automation,
                        sources.log,
                        sources.actionsByExecution,
                        sources.conversationLabels,
                        sources.language,
                        sources.diagnosis,
                        sources.stats,
                    )
                    // B31: mentre arma/rifiuta/elimina è in corso la bozza o la regola scompare dalle
                    // tabelle PRIMA che l'azione chiuda la schermata. Quel vuoto non è «regola non
                    // disponibile»: si tiene l'ultimo stato valido (col footer disabilitato) fino al
                    // Close. Senza un'azione in corso il vuoto è reale (bozza sostituita o rimossa).
                    else -> if (actionInFlight.get() && mutableState.value.detail != null) {
                        return@collectLatest
                    } else {
                        DetailViewState(loading = false, missing = true)
                    }
                }
                // S3: se questo blocco viene annullato dentro draftState (nuova emissione) non si
                // arriva qui, quindi displayedDraft resta quello che lo schermo mostra davvero.
                displayedDraft = sources.draft
                displayedAutomation = sources.automation
                mutableState.value = next.withActionInProgress(actionInFlight.get()).withLiveExtras()
            }
        }
    }

    /**
     * Esegue un'azione del footer in modo esclusivo (B26). Un secondo tocco mentre la prima è in corso
     * è ignorato; [block] restituisce true se ha emesso un Close: in quel caso il flag resta vero
     * (la schermata si sta chiudendo e la regola/bozza non esiste più come prima).
     */
    private fun runExclusive(block: suspend () -> Boolean) {
        if (!actionInFlight.compareAndSet(false, true)) return
        publishActionInProgress()
        viewModelScope.launch {
            var closing = false
            try {
                closing = block()
            } finally {
                if (!closing) {
                    actionInFlight.set(false)
                    publishActionInProgress()
                }
            }
        }
    }

    private fun publishActionInProgress() {
        mutableState.update { it.withActionInProgress(actionInFlight.get()).withLiveExtras() }
    }

    fun onArm() {
        val snapshot = displayedDraft ?: return
        runExclusive {
            try {
                // B31: l'arm (commit + registrazione degli allarmi/geofence) non deve essere
                // interrotto dall'uscita dalla schermata, che cancella viewModelScope: girerebbe a
                // metà e la regola resterebbe armata ma non registrata. Lo esegue lo scope
                // applicativo; qui si aspetta soltanto il risultato.
                val outcome = applicationScope.async {
                    approvals.arm(snapshot.id, snapshot.revision, snapshot.fingerprint)
                }.await()
                when (val result = outcome) {
                    is FlowArmResult.Armed -> closeWith(
                        language.pick(
                            "Rule armed: ${result.automation.name}",
                            "Regola armata: ${result.automation.name}",
                        ),
                    )
                    FlowArmResult.Missing -> closeWith(
                        language.pick("Draft no longer available.", "Bozza non più disponibile."),
                    )
                    is FlowArmResult.Stale -> stayWith(
                        language.pick(
                            "The draft changed; review the new revision.",
                            "La bozza è cambiata: controlla la nuova revisione.",
                        ),
                    )
                    is FlowArmResult.ValidationFailed -> stayWith(
                        result.issues.firstOrNull { it.severity == Severity.ERROR }?.let { issue ->
                            val reason = ValidationMessages.text(issue, language)
                            language.pick(
                                "The rule failed local validation: $reason",
                                "La regola non supera i controlli di sicurezza: $reason",
                            )
                        } ?: language.pick(
                            "The rule failed local validation.",
                            "La regola non supera i controlli di sicurezza.",
                        ),
                    )
                    FlowArmResult.PolicyUnavailable -> stayWith(
                        language.pick(
                            "Device policy is unavailable.",
                            "Policy del dispositivo non disponibile.",
                        ),
                    )
                    FlowArmResult.LocationUnavailable -> stayWith(
                        language.pick(
                            "Current location is unavailable.",
                            "Posizione attuale non disponibile.",
                        ),
                    )
                    // 0.8: il tag della regola si legge all'attivazione, in primo piano.
                    is FlowArmResult.NfcTagNotRead -> stayWith(
                        when (result.reason) {
                            NfcTagReadResult.NoNfc -> language.pick(
                                "This phone has no NFC.",
                                "Questo telefono non ha l'NFC.",
                            )
                            NfcTagReadResult.NfcOff -> language.pick(
                                "NFC is off: turn it on and arm the rule again.",
                                "L'NFC è spento: accendilo e arma di nuovo la regola.",
                            )
                            NfcTagReadResult.TimedOut -> language.pick(
                                "No tag was read: hold it to the phone when you arm the rule.",
                                "Nessun tag letto: avvicinalo al telefono quando armi la regola.",
                            )
                            else -> language.pick("The tag was not read.", "Tag non letto.")
                        },
                    )
                    FlowArmResult.IntegrityFailure -> stayWith(
                        language.pick("Invalid draft integrity.", "Integrità della bozza non valida."),
                    )
                    FlowArmResult.AutomationConflict -> stayWith(
                        language.pick(
                            "The rule changed during approval.",
                            "La regola è cambiata durante l'approvazione.",
                        ),
                    )
                    is FlowArmResult.RegistrationFailed -> closeWith(
                        language.pick(
                            "Rule saved but disabled: scheduling failed.",
                            "Regola salvata ma disattivata: pianificazione non riuscita.",
                        ),
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                stayWith(language.pick("Unable to arm the rule.", "Impossibile armare la regola."))
            }
        }
    }

    fun onReject() {
        val snapshot = displayedDraft ?: return
        runExclusive {
            try {
                when (drafts.delete(snapshot.id, snapshot.revision)) {
                    DraftDeleteResult.Deleted -> closeWith(
                        language.pick("Draft rejected.", "Bozza rifiutata."),
                    )
                    DraftDeleteResult.Missing -> closeWith(
                        language.pick("Draft no longer available.", "Bozza non più disponibile."),
                    )
                    is DraftDeleteResult.Stale -> stayWith(
                        language.pick(
                            "The draft changed; reopen it before rejecting it.",
                            "La bozza è cambiata: riaprila prima di rifiutarla.",
                        ),
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                stayWith(language.pick("Unable to reject the draft.", "Impossibile rifiutare la bozza."))
            }
        }
    }

    /** Emette l'unico Close dell'azione; true = la schermata si sta chiudendo. */
    private suspend fun closeWith(message: String): Boolean {
        mutableEvents.send(DetailEvent.Close(message))
        return true
    }

    /** Messaggio senza chiudere: l'utente può correggere e riprovare; false = footer di nuovo attivo. */
    private suspend fun stayWith(text: String): Boolean {
        message(text)
        return false
    }

    fun onSetEnabled(enabled: Boolean) {
        val automation = displayedAutomation ?: return
        viewModelScope.launch {
            try {
                when (enablement.setEnabled(automation.id, enabled)) {
                    EnablementResult.Updated -> Unit
                    EnablementResult.ReviewRequired ->
                        message(
                            language.pick(
                                "The rule must be reviewed before it can be re-enabled.",
                                "La regola deve essere rivista prima di essere riattivata.",
                            ),
                        )
                    EnablementResult.SchedulingFailed ->
                        message(
                            language.pick(
                                "Scheduling failed: the rule remains disabled.",
                                "Pianificazione non riuscita: la regola è rimasta disattivata.",
                            ),
                        )
                    // B31: l'orario e' passato, non e' un guasto: dice cosa fare.
                    EnablementResult.OneShotInPast -> message(oneShotInPastText(language))
                    EnablementResult.DisableCleanupDeferred ->
                        message(
                            language.pick(
                                "Rule disabled; runtime reconciliation deferred.",
                                "Regola disattivata; riconciliazione rinviata.",
                            ),
                        )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message(language.pick("Unable to update the rule.", "Impossibile aggiornare la regola."))
            }
        }
    }

    fun onDelete() {
        val automation = displayedAutomation ?: return
        runExclusive {
            try {
                store.delete(automation.id)
                // F8: il token della scorciatoia e la scelta del riquadro non valgono più.
                manual.forget(automation.id.value)
                // Lifecycle (task #31-B): la cancellazione è sempre un'azione manuale dell'utente;
                // il logging non deve mai cambiare l'esito del delete (pattern non-fatale standard).
                try {
                    audit.record(
                        AuditEvent(
                            automation.id,
                            AuditKind.RULE_DELETED,
                            System.currentTimeMillis(),
                            detail = "user",
                        ),
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Regola già rimossa: il fallimento del log non riapre l'operazione.
                }
                // Tenta tutte le pulizie: un AlarmManager guasto non deve impedire lo stop
                // della sentinella né l'unregister del PendingIntent geofence.
                var reconciled = true
                if (cancellationSafeOrNull {
                    scheduler.reconcile(ReconcileReason.CAPABILITY_CHANGED)
                } == null) reconciled = false
                if (cancellationSafeOrNull { connectivity.reconcile() } == null) reconciled = false
                if (cancellationSafeOrNull {
                    geofence.reconcile(recreateOsRegistrations = false)
                } == null) reconciled = false
                // I sensori hanno la loro registrazione fisica: senza questo giro una regola
                // sensore eliminata terrebbe il sensore registrato fino al prossimo bootstrap.
                if (cancellationSafeOrNull { sensor.reconcile() } == null) reconciled = false
                closeWith(
                    if (reconciled) {
                        language.pick("Rule deleted.", "Regola eliminata.")
                    } else {
                        language.pick(
                            "Rule deleted; runtime cleanup deferred.",
                            "Regola eliminata; pulizia runtime rinviata.",
                        )
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                stayWith(language.pick("Unable to delete the rule.", "Impossibile eliminare la regola."))
            }
        }
    }

    /**
     * «Perché non è scattata?»: legge una volta capability, sveglia e geofence della regola
     * mostrata. Una nuova richiesta (Ricontrolla) sostituisce quella in corso. Mai per una bozza.
     */
    fun onDiagnose() {
        val automation = displayedAutomation ?: return
        if (displayedDraft != null) return
        diagnosisJob?.cancel()
        diagnosisJob = viewModelScope.launch {
            try {
                val (causes, registration) = withContext(Dispatchers.IO) {
                    probe.blockCauses(automation.requiredCapabilities) to
                        geofenceState.get(automation.id)
                }
                val alarm = database.scheduledTimeAlarmDao().get(automation.id.value)
                // 0.8: una regola-intervallo dice se è in corso (e quanti valori rimetterà).
                val span = if (automation.exit != null) {
                    runCatching { spans?.get(automation.id) }.getOrNull()
                } else {
                    null
                }
                diagnosisInputs.value = DiagnosisSnapshot(
                    automationId = automation.id,
                    fingerprint = automation.approvalFingerprint,
                    blockCauses = causes,
                    alarm = alarm,
                    geofence = registration,
                    checkedAtMillis = System.currentTimeMillis(),
                    span = span,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message(language.pick("Unable to run the check.", "Impossibile eseguire il controllo."))
            }
        }
    }

    fun onRunNow() {
        val automation = displayedAutomation
        if (automation == null || !ManualRuleCatalog.isRunnableManual(automation)) {
            mutableEvents.trySend(DetailEvent.Message(runNowUnavailable(language)))
            return
        }
        // F8: una regola manuale armata parte dalla strada normale del motore (impronta, capacità,
        // condizioni, cooldown, Log). Qui si dice solo com'è andata la consegna.
        viewModelScope.launch {
            try {
                message(
                    when (val result = manual.run(automation.id.value)) {
                        is ManualRunResult.Accepted ->
                            if (result.paused && !manual.paused.value) {
                                // 0.7.2: non è la pausa globale ma un gruppo (etichetta) di questa regola.
                                language.pick(
                                    "A label group of this rule is paused: the run was skipped. Resume the group to run it.",
                                    "Un gruppo (etichetta) di questa regola è in pausa: l'avvio è stato saltato. " +
                                        "Riprendi il gruppo per farla partire.",
                                )
                            } else if (result.paused) {
                                language.pick(
                                    "Automations are paused: the run was skipped. Resume them to run rules.",
                                    "Le automazioni sono in pausa: l'avvio è stato saltato. Riprendile per far partire le regole.",
                                )
                            } else {
                                language.pick("Rule started.", "Regola avviata.")
                            }
                        is ManualRunResult.Rejected -> language.pick(
                            "This rule cannot be started now.",
                            "Questa regola non si può avviare adesso.",
                        )
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message(language.pick("Unable to start the rule.", "Impossibile avviare la regola."))
            }
        }
    }

    /** F8: propone al launcher la scorciatoia della regola manuale sulla schermata Home. */
    fun onAddToHome() {
        val automation = displayedAutomation ?: return
        viewModelScope.launch {
            try {
                message(
                    when (manual.addToHome(automation.id.value)) {
                        AddToHomeResult.REQUESTED -> language.pick(
                            "Shortcut requested: confirm it from the Home screen.",
                            "Scorciatoia richiesta: conferma dalla schermata Home.",
                        )
                        AddToHomeResult.UNSUPPORTED -> language.pick(
                            "This launcher does not support shortcuts on the Home screen.",
                            "Questo launcher non supporta le scorciatoie sulla schermata Home.",
                        )
                        AddToHomeResult.UNAVAILABLE -> language.pick(
                            "Only an armed manual rule can be added to the Home screen.",
                            "Solo una regola manuale armata si può aggiungere alla schermata Home.",
                        )
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message(language.pick("Unable to add the shortcut.", "Impossibile aggiungere la scorciatoia."))
            }
        }
    }

    /** F8: sceglie questa regola per il riquadro delle impostazioni rapide "Argus: esegui regola". */
    fun onUseInTile() {
        val automation = displayedAutomation ?: return
        if (!ManualRuleCatalog.isRunnableManual(automation)) return
        manual.useInTile(automation.id.value)
        mutableEvents.trySend(
            DetailEvent.Message(
                language.pick(
                    "The quick-settings tile now runs \u201c${automation.name}\u201d.",
                    "Il riquadro delle impostazioni rapide ora esegue \u00ab${automation.name}\u00bb.",
                ),
            ),
        )
    }

    fun onAskEdit() {
        val automation = displayedAutomation
        val draft = displayedDraft
        val name = draft?.draft?.name ?: automation?.name ?: return
        val recreating = draft == null && automation?.status == AutomationStatus.NEEDS_REVIEW
        mutableEvents.trySend(
            DetailEvent.OpenChat(
                prompt = if (recreating) {
                    language.pick("Recreate as a new rule “$name”: ", "Ricrea come nuova regola «$name»: ")
                } else {
                    language.pick("Edit the rule “$name”: ", "Modifica la regola «$name»: ")
                },
                automationId = automation?.takeIf {
                    draft == null && it.status in setOf(
                        AutomationStatus.ARMED,
                        AutomationStatus.DISABLED,
                    )
                }?.id?.value,
                automationFingerprint = automation?.takeIf {
                    draft == null && it.status in setOf(
                        AutomationStatus.ARMED,
                        AutomationStatus.DISABLED,
                    )
                }?.approvalFingerprint,
                draftId = draft?.id?.value,
                draftRevision = draft?.revision,
                baseDraft = draft?.draft ?: automation?.takeIf { !recreating }?.toDraft(),
            ),
        )
    }

    private suspend fun draftState(
        snapshot: PendingDraft,
        records: List<AuditLogRecord>,
        actionsByExecution: Map<String, List<ActionResultEntity>>,
        conversationLabels: Map<String, String>,
        language: RenderLanguage,
        approved: Automation? = null,
    ): DetailViewState {
        val review = cancellationSafeOrNull { approvals.review(snapshot.id) }
        val rule = RuleRenderMapper.mapDraft(snapshot.draft, conversationLabels, language)
        // 0.7.2: la bozza sostituisce una regola già approvata: «Cosa cambia», confrontando le due rese.
        val changes = approved
            ?.takeIf {
                it.id == snapshot.automationId &&
                    (it.status == AutomationStatus.ARMED || it.status == AutomationStatus.DISABLED)
            }
            ?.let { RuleRenderDiff.diff(RuleRenderMapper.map(it, conversationLabels, language), rule) }
        val warnings = if (review == null) {
            listOf(
                UiWarning(
                    Severity.ERROR,
                    "draft_review_unavailable",
                    ValidationMessages.text("draft_review_unavailable", language),
                ),
            )
        } else {
            reviewWarnings(review, language)
        } + listOfNotNull(
            smsCodeDelayWarning(snapshot.draft.allTriggers, Build.VERSION.SDK_INT, language),
        )
        val canArm = review?.canArm == true && warnings.none { it.severity == Severity.ERROR }
        val recent = recentRuns(snapshot.automationId.value, records, actionsByExecution, language)
        return DetailViewState(
            detail = AutomationDetailState(
                id = snapshot.id.value,
                name = snapshot.draft.name,
                status = StatusBadge.PENDING_APPROVAL,
                rule = rule,
                rationale = snapshot.draft.rationale.takeIf(String::isNotBlank),
                warnings = warnings,
                canArm = canArm,
                armBlockedReason = warnings.firstOrNull { it.severity == Severity.ERROR }?.text,
                estimatedLlmCallsPerDay = generativeEstimate(
                    snapshot.draft.actions,
                    snapshot.draft.exit?.actions,
                    program = AutomationSchema.versionFor(snapshot.draft) == AUTOMATION_SCHEMA_VERSION_P4,
                    language,
                ),
                recentRuns = recent,
                geofencePreviewLabel = (snapshot.draft.trigger as? Trigger.Geofence)
                    ?.takeIf { it.resolveCurrentLocation }
                    ?.let {
                        language.pick(
                            "Location: current position at activation time",
                            "Posizione: quella attuale al momento dell'attivazione",
                        )
                    },
                runNowBlockedReason = runNowBlockedReason(language),
                // 0.8: una bozza si prova a secco prima di armarla.
                dryRunAvailable = true,
                verifiedStateReaders = review?.verifiedStateQueries.orEmpty().map { evidence ->
                    readerProbeLabel(evidence.family, evidence.valueType, language)
                },
                usesShizuku = requiresShizuku(
                    CapabilityRequirements.derive(snapshot.draft),
                ),
                appInfo = appInfoFor(snapshot.draft.trigger, snapshot.draft.actions, snapshot.draft.exit),
                canChangeApp = snapshot.integrityError == null,
                // S8: una bozza importata da file lo dice in approvazione.
                imported = snapshot.createdBy == CreatedBy.IMPORT,
                changes = changes,
            ),
            automationId = snapshot.automationId.value,
            loading = false,
        )
    }

    private suspend fun automationState(
        automation: Automation,
        records: List<AuditLogRecord>,
        actionsByExecution: Map<String, List<ActionResultEntity>>,
        conversationLabels: Map<String, String>,
        language: RenderLanguage,
        snapshot: DiagnosisSnapshot?,
        stats: RuleStatsUi?,
    ): DetailViewState {
        val rule = RuleRenderMapper.map(automation, conversationLabels, language)
        // F8: "Esegui ora" e gli ingressi manuali esistono solo per una regola `manual` armata.
        val manualEntry = if (ManualRuleCatalog.isRunnableManual(automation)) {
            ManualEntryUi(
                canPinShortcut = manual.canPinShortcut(),
                isTileRule = manual.tileRuleId.value == automation.id.value,
                paused = manual.paused.value,
            )
        } else {
            null
        }
        val warnings = buildList {
            smsCodeDelayWarning(automation.allTriggers, Build.VERSION.SDK_INT, language)?.let(::add)
            rule.privacyNote?.let {
                add(UiWarning(Severity.WARNING, "privacy_generative", it))
            }
            if (automation.status == AutomationStatus.NEEDS_REVIEW) {
                add(
                    UiWarning(
                        Severity.ERROR,
                        "schema_or_integrity_review",
                        ValidationMessages.text("schema_or_integrity_review", language),
                    ),
                )
            }
        }
        return DetailViewState(
            detail = AutomationDetailState(
                id = automation.id.value,
                name = automation.name,
                status = automation.status.toStatusBadge(),
                rule = rule,
                rationale = null,
                warnings = warnings,
                canArm = false,
                armBlockedReason = warnings.firstOrNull { it.severity == Severity.ERROR }?.text,
                estimatedLlmCallsPerDay = generativeEstimate(
                    automation.actions,
                    automation.exit?.actions,
                    program = AutomationSchema.requiresP4(automation),
                    language,
                ),
                recentRuns = recentRuns(automation.id.value, records, actionsByExecution, language),
                geofencePreviewLabel = null,
                canRunNow = manualEntry != null,
                runNowBlockedReason = if (manualEntry == null) runNowBlockedReason(language) else null,
                manual = manualEntry,
                diagnosis = diagnosisOf(automation, records, snapshot, language),
                diagnosisAvailable = true,
                // Le statistiche hanno senso per una regola salvata e attiva nel tempo (armata o
                // disattivata); una da rivedere non scatta e il suo journal non è più significativo.
                stats = stats.takeIf {
                    automation.status == AutomationStatus.ARMED || automation.status == AutomationStatus.DISABLED
                },
                usesShizuku = requiresShizuku(automation.requiredCapabilities),
                otpUpgrade = otpUpgradeOf(automation) != null,
                appInfo = appInfoFor(automation.trigger, automation.actions, automation.exit),
                // Una regola armata non si modifica mai in place: «Cambia app» ne fa una bozza di modifica.
                canChangeApp = automation.status == AutomationStatus.ARMED ||
                    automation.status == AutomationStatus.DISABLED,
                canShare = sharing != null && automation.isBackupExportable(),
                // 0.8: «Prova a secco» simula senza eseguire, anche una regola da rivedere.
                dryRunAvailable = true,
            ),
            automationId = automation.id.value,
            loading = false,
        )
    }

    /**
     * La diagnosi si ricostruisce a ogni emissione dagli input letti una volta (lingua e log
     * compresi). Se la regola ha cambiato revisione da quando è stata chiesta, quegli input non
     * la riguardano più: si azzera e l'utente può ricontrollare.
     */
    private fun diagnosisOf(
        automation: Automation,
        records: List<AuditLogRecord>,
        snapshot: DiagnosisSnapshot?,
        language: RenderLanguage,
    ): RuleDiagnosisUi? {
        if (snapshot == null ||
            snapshot.automationId != automation.id ||
            snapshot.fingerprint != automation.approvalFingerprint
        ) {
            return null
        }
        return buildRuleDiagnosis(
            DiagnosisInputs(automation, snapshot.blockCauses, snapshot.alarm, snapshot.geofence, records, snapshot.span),
            snapshot.checkedAtMillis,
            language,
        )
    }

    // --- 0.7.0: nome delle app, banner salute e «Cambia app» ------------------------------------

    /**
     * Nome (se il telefono lo sa) e presenza di ogni package nominato dalla regola. Un errore del sistema
     * non toglie niente alla schermata: senza informazioni non si scrive né un nome né un avviso.
     */
    private suspend fun appInfoFor(
        trigger: dev.argus.engine.model.Trigger,
        actions: List<Action>,
        exit: ExitSpec?,
    ): Map<String, AppInfoUi> {
        val packages = AppPackages.refs(trigger, actions, exit).map { it.pkg }.distinct()
        if (packages.isEmpty()) return emptyMap()
        return try {
            val names = appCatalog.launchableApps().associate { it.packageName to it.label }
            packages.associateWith { pkg ->
                AppInfoUi(name = names[pkg], installed = pkg in names || appCatalog.isInstalled(pkg))
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** Parti dello stato che cambiano fuori dal flusso della regola: banner salute ed elenco delle app. */
    private fun DetailViewState.withLiveExtras(): DetailViewState {
        val current = detail ?: return this
        val banner = detailEngineBanner(shizukuStatus, current.usesShizuku, batteryExempt())
        val choices = appChoices.value
        val labels = ruleLabelsUi()
        val manualEntry = current.manual?.let { entry ->
            entry.copy(paused = manual.paused.value || labelSnapshot.value.isRulePaused(current.id))
        }
        // Il foglio «Condividi» vale solo per la regola per cui è stato aperto e finché si può condividere.
        val share = shareTexts.value?.takeIf { current.canShare }
        val option = beforeUnlockUi()
        return if (current.banner == banner && current.appChoices == choices && current.labels == labels &&
            current.manual == manualEntry && current.share == share && current.beforeUnlock == option
        ) {
            this
        } else {
            copy(
                detail = current.copy(
                    banner = banner,
                    appChoices = choices,
                    labels = labels,
                    manual = manualEntry,
                    share = share,
                    beforeUnlock = option,
                ),
            )
        }
    }

    // --- 0.8: «Attiva anche prima dello sblocco» -------------------------------------------------------

    /**
     * Offered only for the SAVED rule on screen (armed or disabled, never a draft) when it qualifies. On = opted in
     * for exactly this approved revision.
     */
    private fun beforeUnlockUi(): BeforeUnlockUi? {
        val automation = displayedAutomation ?: return null
        if (displayedDraft != null) return null
        if (automation.status != AutomationStatus.ARMED && automation.status != AutomationStatus.DISABLED) return null
        if (!DirectBootPolicy.qualifies(automation)) return null
        val fingerprint = automation.approvalFingerprint ?: return null
        return BeforeUnlockUi(enabled = beforeUnlock.optIns.value[automation.id] == fingerprint)
    }

    /** Switches the option on (for the revision on screen) or off. No new revision, fingerprint or approval. */
    fun onSetBeforeUnlock(enabled: Boolean) {
        val automation = displayedAutomation ?: return
        if (displayedDraft != null) return
        if (!enabled) {
            beforeUnlock.remove(automation.id)
            return
        }
        val fingerprint = automation.approvalFingerprint ?: return
        if (!DirectBootPolicy.qualifies(automation)) return
        val others = beforeUnlock.optIns.value.keys - automation.id
        if (others.size >= DirectBootCopy.MAX_RULES) {
            mutableEvents.trySend(
                DetailEvent.Message(
                    language.pick(
                        "At most ${DirectBootCopy.MAX_RULES} rules can be active before unlock.",
                        "Al massimo ${DirectBootCopy.MAX_RULES} regole possono essere attive prima dello sblocco.",
                    ),
                ),
            )
            return
        }
        beforeUnlock.set(automation.id, fingerprint)
    }

    /**
     * 0.7.2: etichette della regola SALVATA che lo schermo mostra (una bozza non si etichetta) e quelle già in
     * uso da proporre. Si leggono dalla directory, fuori dal flusso della regola: non la toccano.
     */
    private fun ruleLabelsUi(): RuleLabelsUi? {
        val automation = displayedAutomation ?: return null
        if (displayedDraft != null) return null
        val snapshot = labelSnapshot.value
        return RuleLabelsUi(
            labels = snapshot.byRule[automation.id.value].orEmpty().map { RuleLabelUi(it, snapshot.isPaused(it)) },
            existing = snapshot.allLabels,
        )
    }

    /** 0.7.2: aggiunge un'etichetta. Nessuna nuova revisione, impronta o approvazione: la regola non cambia. */
    fun onAddLabel(label: String) {
        val automation = displayedAutomation ?: return
        if (displayedDraft != null) return
        viewModelScope.launch {
            val result = try {
                ruleLabels.add(automation.id, label)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            labelAddMessage(result, language)?.let { mutableEvents.send(DetailEvent.Message(it)) }
        }
    }

    /** 0.7.2: toglie un'etichetta; se era l'ultima regola dell'etichetta, l'etichetta sparisce. */
    fun onRemoveLabel(label: String) {
        val automation = displayedAutomation ?: return
        viewModelScope.launch {
            val removed = try {
                ruleLabels.remove(automation.id, label)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
            if (!removed) {
                mutableEvents.send(
                    DetailEvent.Message(
                        language.pick("Unable to remove the label.", "Impossibile togliere l'etichetta."),
                    ),
                )
            }
        }
    }

    // --- 0.7.2: «Condividi» ------------------------------------------------------------------------

    /**
     * Apre il foglio «Condividi regola» con i due testi della regola mostrata (senza dati personali e integrale).
     * Una bozza non si condivide; una regola troppo grande per il file di backup lo dice.
     */
    fun onShare() {
        val automation = displayedAutomation?.takeIf { displayedDraft == null } ?: return
        val service = sharing ?: return
        viewModelScope.launch {
            val texts = try {
                withContext(Dispatchers.Default) { service.texts(automation) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            if (texts == null) {
                message(shareUnavailableText(language))
                return@launch
            }
            shareTexts.value = RuleShareUi(
                ruleName = automation.name,
                stripped = RuleShareText(texts.stripped.text, texts.stripped.compactText),
                full = RuleShareText(texts.full.text, texts.full.compactText),
                fileName = RulesBackupFormat.shareFileName(automation.name),
            )
            mutableState.update { it.withLiveExtras() }
        }
    }

    fun onDismissShare() {
        shareTexts.value = null
        mutableState.update { it.withLiveExtras() }
    }

    /** Il testo da condividere, copiare o salvare dal foglio aperto; `null` se il foglio è chiuso. */
    fun shareText(stripPersonalData: Boolean): String? = shareTexts.value?.text(stripPersonalData)?.text

    /** Nome proposto da «Salva file»; `null` se il foglio è chiuso. */
    fun shareFileName(): String? = shareTexts.value?.fileName

    /** «Salva file»: scrive il testo scelto nel documento indicato dall'utente. [destination] null = annullato. */
    fun onSaveShareFile(destination: Uri?, stripPersonalData: Boolean) {
        if (destination == null) return
        // Foglio chiuso = il processo è stato riavviato durante la scelta del file: il documento è rimasto vuoto.
        val text = shareText(stripPersonalData) ?: run {
            mutableEvents.trySend(
                DetailEvent.Message(
                    language.pick(
                        "Nothing was written to the file: share the rule again.",
                        "Nel file non è stato scritto nulla: condividi di nuovo la regola.",
                    ),
                ),
            )
            return
        }
        val service = sharing ?: return
        viewModelScope.launch {
            val saved = service.save(destination, text)
            message(
                if (saved) {
                    language.pick("Rule saved to the file.", "Regola salvata nel file.")
                } else {
                    language.pick("Unable to write the file.", "Impossibile scrivere il file.")
                },
            )
        }
    }

    private fun shareUnavailableText(l: RenderLanguage) = l.pick(
        "This rule cannot be shared: it is not readable or it is too large for a file.",
        "Questa regola non si può condividere: non è leggibile o è troppo grande per un file.",
    )

    private fun batteryExempt(): Boolean {
        val app = context ?: return true
        return runCatching {
            app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName)
        }.getOrDefault(false)
    }

    /** «Cambia app» apre l'elenco: lo carica una volta per apertura. Resta sul telefono. */
    fun onLoadAppChoices() {
        appChoices.value = null
        mutableState.update { it.withLiveExtras() }
        viewModelScope.launch {
            val apps = try {
                appCatalog.launchableApps().map { AppChoiceUi(it.packageName, it.label) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyList()
            }
            appChoices.value = apps
            mutableState.update { it.withLiveExtras() }
        }
    }

    /**
     * «Cambia app»: sostituisce il package dello [slot] con [packageName]. Mai una modifica silenziosa:
     *  - su una BOZZA nasce una nuova revisione (nuova impronta) e l'utente deve riapprovarla;
     *  - su una regola ARMATA o disattivata la regola non si tocca: si crea una bozza di modifica (D5) e si
     *    apre la sua approvazione. La regola resta com'è finché l'utente non arma la modifica.
     * La nuova scelta passa dal validatore come ogni altra bozza (per esempio un package vietato resta un ERROR).
     */
    fun onChangeApp(slot: Int, packageName: String) {
        val draft = displayedDraft
        val automation = displayedAutomation
        runExclusive {
            try {
                when {
                    draft != null -> changeDraftApp(draft, slot, packageName)
                    automation != null &&
                        (automation.status == AutomationStatus.ARMED || automation.status == AutomationStatus.DISABLED) ->
                        changeArmedApp(automation, slot, packageName)
                    else -> stayWith(cannotChangeAppText(language))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                stayWith(cannotChangeAppText(language))
            }
        }
    }

    private suspend fun changeDraftApp(snapshot: PendingDraft, slot: Int, packageName: String): Boolean {
        val replaced = AppPackages.replace(snapshot.draft.trigger, snapshot.draft.actions, slot, packageName, snapshot.draft.exit)
            ?: return stayWith(cannotChangeAppText(language))
        if (replaced == AppPackages.Replaced(snapshot.draft.trigger, snapshot.draft.actions, snapshot.draft.exit)) {
            return stayWith(sameAppText(language))
        }
        val revised = snapshot.draft.copy(
            trigger = replaced.trigger,
            actions = replaced.actions,
            exit = replaced.exit,
            // La prosa del modello descriveva l'app di prima: non resta accanto a una regola che ne usa un'altra.
            rationale = "",
        )
        return when (
            drafts.revise(
                id = snapshot.id,
                expectedRevision = snapshot.revision,
                draft = revised,
                priority = snapshot.priority,
                atMillis = System.currentTimeMillis(),
            )
        ) {
            is DraftWriteResult.Saved -> stayWith(appChangedDraftText(language))
            is DraftWriteResult.Conflict -> stayWith(
                language.pick(
                    "The draft changed; review the new revision.",
                    "La bozza è cambiata: controlla la nuova revisione.",
                ),
            )
            is DraftWriteResult.Rejected -> stayWith(cannotChangeAppText(language))
        }
    }

    private suspend fun changeArmedApp(automation: Automation, slot: Int, packageName: String): Boolean {
        val replaced = AppPackages.replace(automation.trigger, automation.actions, slot, packageName, automation.exit)
            ?: return stayWith(cannotChangeAppText(language))
        if (replaced == AppPackages.Replaced(automation.trigger, automation.actions, automation.exit)) {
            return stayWith(sameAppText(language))
        }
        val editDraft = automation.toDraft()
            .copy(trigger = replaced.trigger, actions = replaced.actions, exit = replaced.exit)
        return createEditDraft(automation, editDraft, appChangedArmedText(language), cannotChangeAppText(language))
    }

    /** Una modifica di una regola salvata diventa una bozza da approvare: la regola non si tocca. */
    private suspend fun createEditDraft(
        automation: Automation,
        editDraft: AutomationDraft,
        created: String,
        failed: String,
    ): Boolean {
        val fingerprint = automation.approvalFingerprint ?: return stayWith(failed)
        val newId = DraftId(UUID.randomUUID().toString())
        return when (
            val result = drafts.create(
                NewDraft(
                    id = newId,
                    automationId = automation.id,
                    draft = editDraft,
                    createdBy = automation.createdBy.takeUnless { it == CreatedBy.IMPORT } ?: CreatedBy.USER,
                    priority = automation.priority,
                    atMillis = System.currentTimeMillis(),
                    expectedAutomationFingerprint = fingerprint,
                ),
            )
        ) {
            is DraftWriteResult.Saved -> {
                mutableEvents.send(DetailEvent.Message(created))
                mutableEvents.send(DetailEvent.OpenDetail(result.snapshot.id.value))
                false
            }
            is DraftWriteResult.Conflict -> {
                // Esiste già una modifica in attesa su questa regola: la si apre, non se ne crea una seconda.
                val existing = drafts.observeAll().first().firstOrNull { it.automationId == automation.id }
                if (existing != null) {
                    mutableEvents.send(DetailEvent.Message(editAlreadyPendingText(language)))
                    mutableEvents.send(DetailEvent.OpenDetail(existing.id.value))
                    false
                } else {
                    stayWith(failed)
                }
            }
            is DraftWriteResult.Rejected -> stayWith(failed)
        }
    }

    /** 0.8.2: propone l'estrattore OTP al posto della vecchia regex, sempre come bozza da approvare. */
    fun onUseOtpCopy() {
        val automation = displayedAutomation?.takeIf { displayedDraft == null } ?: return
        val upgraded = otpUpgradeOf(automation) ?: return
        val failure = { language.pick("Unable to prepare the change.", "Impossibile preparare la modifica.") }
        runExclusive {
            try {
                createEditDraft(
                    automation,
                    upgraded,
                    language.pick(
                        "Edit draft created. The armed rule is unchanged until you approve the new version.",
                        "Bozza di modifica creata. La regola armata resta com'è finché non approvi la nuova versione.",
                    ),
                    failure(),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                stayWith(failure())
            }
        }
    }

    /** La regola con le vecchie regex «4-8 cifre» sostituite dall'estrattore; null se non ce ne sono. */
    private fun otpUpgradeOf(automation: Automation): AutomationDraft? {
        if (automation.status != AutomationStatus.ARMED && automation.status != AutomationStatus.DISABLED) return null
        val current = automation.toDraft()
        val upgraded = current.rewriteParts(
            onAction = { action ->
                if (action is Action.CopyToClipboard && action.extractionRegex?.let(DIGIT_CODE_REGEX::containsMatchIn) == true) {
                    Action.CopyToClipboard(extract = ClipboardExtract.OTP)
                } else {
                    action
                }
            },
        )
        return upgraded.takeIf { it != current }
    }

    private fun cannotChangeAppText(l: RenderLanguage) =
        l.pick("Unable to change the app.", "Impossibile cambiare l'app.")

    private fun sameAppText(l: RenderLanguage) =
        l.pick("The rule already uses that app.", "La regola usa già quell'app.")

    private fun appChangedDraftText(l: RenderLanguage) = l.pick(
        "App changed. The draft is a new revision: check it again before arming.",
        "App cambiata. La bozza è una nuova revisione: ricontrollala prima di armare.",
    )

    private fun appChangedArmedText(l: RenderLanguage) = l.pick(
        "Edit draft created. The armed rule is unchanged until you approve the new version.",
        "Bozza di modifica creata. La regola armata non cambia finché non approvi la nuova versione.",
    )

    private fun editAlreadyPendingText(l: RenderLanguage) = l.pick(
        "This rule already has an edit waiting for approval: change the app there.",
        "Questa regola ha già una modifica in attesa di approvazione: cambia l'app lì.",
    )


    private fun runNowBlockedReason(language: RenderLanguage): String = runNowUnavailable(language)

    private fun runNowUnavailable(language: RenderLanguage): String = language.pick(
        "Run now is not available yet.",
        "Esegui ora non è ancora disponibile.",
    )

    private fun recentRuns(
        automationId: String,
        records: List<AuditLogRecord>,
        actionsByExecution: Map<String, List<ActionResultEntity>>,
        language: RenderLanguage,
    ) = records
        .filter { it.automationId == automationId }
        .take(RECENT_RUN_LIMIT)
        .map { record ->
            val actions = record.executionId?.let(actionsByExecution::get).orEmpty()
            val row = record.toLogRow(actions, language)
            // B31: nel Dettaglio il motivo dice cosa fare, non solo che è fallito.
            if (record.kind == AuditKind.ENABLE_FAILED && record.detail == ONE_SHOT_IN_PAST) {
                row.copy(summary = oneShotInPastText(language))
            } else {
                row
            }
        }
        .toList()

    /**
     * Nota di costo in approvazione (S10): il caso peggiore di chiamate AI a ogni scatto, non solo il
     * cooldown. Un `while` moltiplica le chiamate del suo corpo; un programma si ferma comunque al
     * tetto [ProgramInterpreter.MAX_GENERATIVE_CALLS_PER_EXECUTION].
     */
    private fun generativeEstimate(
        actions: List<Action>,
        endActions: List<Action>?,
        program: Boolean,
        language: RenderLanguage,
    ): String? {
        // Inizio e fine sono due esecuzioni, ognuna col suo tetto.
        fun perExecution(list: List<Action>): Long {
            val worst = worstCaseAiCalls(list)
            if (!program) return worst
            val attempts = if (hasConstrainedCall(list)) AiCallBounds.ATTEMPTS else 1
            return worst.coerceAtMost(ProgramInterpreter.MAX_GENERATIVE_CALLS_PER_EXECUTION.toLong() * attempts)
        }
        val calls = perExecution(actions) + perExecution(endActions.orEmpty())
        if (calls <= 0L) return null
        if (endActions != null) {
            return language.pick(
                "At most $calls AI calls each time it starts and ends; minimum cooldown 60 s between two runs",
                "Al massimo $calls chiamate AI ogni volta che comincia e finisce; cooldown minimo 60 s tra due esecuzioni",
            )
        }
        return if (calls == 1L) {
            language.pick(
                "At most 1 AI call each time it runs; minimum cooldown 60 s between two runs",
                "Al massimo 1 chiamata AI a ogni esecuzione; cooldown minimo 60 s tra due esecuzioni",
            )
        } else {
            language.pick(
                "At most $calls AI calls each time it runs; minimum cooldown 60 s between two runs",
                "Al massimo $calls chiamate AI a ogni esecuzione; cooldown minimo 60 s tra due esecuzioni",
            )
        }
    }

    /** Chiamate AI nel percorso più costoso: rami dell'if al massimo, corpo del while per le iterazioni. */
    private fun worstCaseAiCalls(actions: List<Action>): Long = actions.fold(0L) { total, action ->
        val calls = when (action) {
            is Action.If -> maxOf(worstCaseAiCalls(action.then), worstCaseAiCalls(action.orElse))
            is Action.While -> worstCaseAiCalls(action.body) *
                (action.maxIterations?.toLong() ?: AiCallBounds.WHILE_ITERATIONS)
            // Una risposta vincolata fuori forma si richiede una seconda volta.
            is Action.InvokeLlm -> if (action.output != null) AiCallBounds.ATTEMPTS.toLong() else 1L
            else -> if (action.tier == ActionTier.GENERATIVE) 1L else 0L
        }
        (total + calls).coerceAtMost(AiCallBounds.CEILING)
    }

    private fun hasConstrainedCall(actions: List<Action>): Boolean =
        actions.flattened().any { it is Action.InvokeLlm && it.output != null }

    private object AiCallBounds {
        /** Un conteggio da variabile vale fino al tetto del validatore (1000 giri). */
        const val WHILE_ITERATIONS = 1_000L
        /** Solo contro l'overflow: la nota mostra comunque il tetto del programma. */
        const val CEILING = 1_000_000L
        /** Come `GenerativeActionLane`: una risposta vincolata fuori forma si richiede una seconda volta. */
        const val ATTEMPTS = 2
    }

    private fun readerProbeLabel(
        family: StateQueryFamily,
        type: StateValueType,
        language: RenderLanguage,
    ): String {
        val reader = when (family) {
            StateQueryFamily.BUILTIN -> language.pick("built-in state", "stato integrato")
            StateQueryFamily.SETTING -> language.pick("Android setting", "impostazione Android")
            StateQueryFamily.SYSTEM_PROPERTY -> language.pick("system property", "proprietà di sistema")
            StateQueryFamily.SYSFS -> "sysfs"
            StateQueryFamily.DUMPSYS_FIELD -> "dumpsys"
        }
        val valueType = when (type) {
            StateValueType.TEXT -> language.pick("text", "testo")
            StateValueType.NUMBER -> language.pick("number", "numero")
            StateValueType.BOOLEAN -> language.pick("boolean", "booleano")
        }
        return "$reader · $valueType · probe OK"
    }

    private suspend fun message(text: String) {
        mutableEvents.send(DetailEvent.Message(text))
    }

    private fun DetailViewState.withActionInProgress(value: Boolean): DetailViewState =
        if (detail == null || detail.actionInProgress == value) {
            this
        } else {
            copy(detail = detail.copy(actionInProgress = value))
        }

    private companion object {
        const val RECENT_RUN_LIMIT = 5
        const val RECENT_LOG_SCAN_LIMIT = 200
    }
}
