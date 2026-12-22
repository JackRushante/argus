package dev.argus.automation

import dev.argus.automation.apps.AssumeAllInstalled
import dev.argus.automation.apps.InstalledPackageCheck
import dev.argus.automation.nfc.NfcTagReadResult
import dev.argus.automation.nfc.NfcTagReader
import dev.argus.automation.nfc.NoNfcTagReader
import dev.argus.engine.brain.CompileResult
import dev.argus.engine.model.Automation
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.Action
import dev.argus.engine.model.AppControlOp
import dev.argus.engine.model.AppPackages
import dev.argus.engine.model.ApprovalFingerprint
import dev.argus.engine.model.CapabilityRequirements
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.SecretPolicy
import dev.argus.engine.model.StateQueryFamily
import dev.argus.engine.model.StateValueType
import dev.argus.engine.model.Trigger
import dev.argus.engine.model.UserModePolicy
import dev.argus.engine.model.allActions
import dev.argus.engine.model.stateComparisons
import dev.argus.engine.runtime.AuditEvent
import dev.argus.engine.runtime.AuditKind
import dev.argus.engine.runtime.AuditSink
import dev.argus.engine.runtime.AutomationStore
import dev.argus.engine.runtime.FirePolicySnapshotProvider
import dev.argus.engine.runtime.NoopAuditSink
import dev.argus.engine.safety.ApprovalResult
import dev.argus.engine.safety.ApprovalService
import dev.argus.engine.safety.ConflictDetector
import dev.argus.engine.safety.ConflictWarning
import dev.argus.engine.safety.DraftId
import dev.argus.engine.safety.DraftRepository
import dev.argus.engine.safety.DraftReview
import dev.argus.engine.safety.DraftWriteResult
import dev.argus.engine.safety.NewDraft
import dev.argus.engine.safety.PendingDraft
import dev.argus.engine.safety.Severity
import dev.argus.engine.safety.ValidationIssue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.UUID

data class DeviceLocation(
    val latitude: Double,
    val longitude: Double,
    /** Raggio d'incertezza orizzontale dichiarato dal provider; null = qualità ignota. */
    val horizontalAccuracyMeters: Double? = null,
    /** Età monotona del fix quando è stato consegnato; null = freschezza ignota. */
    val ageMillis: Long? = null,
) {
    val valid: Boolean = latitude.isFinite() && longitude.isFinite() &&
        latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
        !(latitude == 0.0 && longitude == 0.0)

    /** Solo un fix fresco con incertezza finita può smentire un bordo annunciato dall'OS. */
    val usableAsContradictoryEvidence: Boolean = valid &&
        horizontalAccuracyMeters?.let { it.isFinite() && it >= 0.0 } == true &&
        ageMillis?.let { it in 0..MAX_CONTRADICTION_FIX_AGE_MILLIS } == true

    companion object {
        const val MAX_CONTRADICTION_FIX_AGE_MILLIS = 30_000L
    }
}

/** 0.8: i nomi delle modalità definite adesso (Room in produzione). */
fun interface UserModeNames {
    suspend fun names(): List<String>
}

fun interface CurrentLocationProvider {
    suspend fun current(): DeviceLocation?
}

/** Deve essere idempotente: può essere richiamato dopo process death o retry. */
fun interface ArmedAutomationRegistrar {
    suspend fun register(automation: Automation): Boolean
}

data class ApprovalFlowReview(
    val draft: DraftReview,
    val conflicts: List<ConflictWarning>,
    /** Esito positivo redatto: identifica query e tipo, mai il valore campione letto. */
    val verifiedStateQueries: List<StateQueryProbeEvidence> = emptyList(),
) {
    val canArm: Boolean = draft.canArm
}

data class StateQueryProbeEvidence(
    val queryId: String,
    val family: StateQueryFamily,
    val valueType: StateValueType,
)

sealed interface DraftSubmissionResult {
    data class Ready(val review: ApprovalFlowReview, val reply: String) : DraftSubmissionResult
    data class NoDraft(val reply: String, val code: String) : DraftSubmissionResult
    data class Rejected(val code: String) : DraftSubmissionResult
    data class Conflict(val currentRevision: Long?) : DraftSubmissionResult
}

sealed interface FlowArmResult {
    data class Armed(val automation: Automation) : FlowArmResult
    data object Missing : FlowArmResult
    data class Stale(val currentRevision: Long) : FlowArmResult
    data class ValidationFailed(val issues: List<ValidationIssue>) : FlowArmResult
    data object PolicyUnavailable : FlowArmResult
    data object LocationUnavailable : FlowArmResult

    /** 0.8: la regola `nfc_tag` va letta all'attivazione e il tag non è stato letto ([reason]). */
    data class NfcTagNotRead(val reason: NfcTagReadResult) : FlowArmResult
    data object IntegrityFailure : FlowArmResult
    data object AutomationConflict : FlowArmResult
    data class RegistrationFailed(val automation: Automation) : FlowArmResult
}

class ApprovalFlow(
    private val drafts: DraftRepository,
    private val approvals: ApprovalService,
    private val automations: AutomationStore,
    private val capabilities: FirePolicySnapshotProvider,
    private val location: CurrentLocationProvider,
    private val registrar: ArmedAutomationRegistrar,
    private val stateQueries: StateQueryProbe = FailClosedStateQueryProbe,
    private val audit: AuditSink = NoopAuditSink,
    private val conflicts: ConflictDetector = ConflictDetector(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val newDraftId: () -> DraftId = { DraftId(UUID.randomUUID().toString()) },
    private val newAutomationId: () -> AutomationId = {
        AutomationId(UUID.randomUUID().toString())
    },
    /** 0.7.0: controllo fatto SUL TELEFONO all'approvazione: un package non installato è un avviso, mai un errore. */
    private val installedPackages: InstalledPackageCheck = AssumeAllInstalled,
    /**
     * 0.8: legge il tag di una regola `nfc_tag` con `resolveTag` all'attivazione, in primo piano, come la
     * posizione «qui» di una geofence. Il default non legge nulla: la regola non si arma.
     */
    private val nfcTags: NfcTagReader = NoNfcTagReader,
    /**
     * 0.8: `true` se su questo telefono una scansione NFC si può verificare (Android 15+). Altrimenti una regola
     * `nfc_tag` con shell o macro sullo schermo si arma con un avviso: quelle azioni non partiranno mai.
     */
    private val nfcScansVerifiable: () -> Boolean = { true },
    /**
     * 0.8: i nomi delle modalità definite adesso. Una regola che ne nomina una che non esiste non si arma
     * (ERROR `user_mode_unknown`). Default: nessuna modalità, quindi fail-closed.
     */
    private val userModes: UserModeNames = UserModeNames { emptyList() },
    /**
     * 0.8: i nomi dei segreti salvati nella cassaforte del telefono (mai i valori). Default: nessuno, quindi
     * una regola che nomina un segreto non si arma finché il caller non cabla la cassaforte.
     */
    private val savedSecrets: suspend () -> Set<String> = { emptySet() },
) {
    suspend fun submit(compile: CompileResult): DraftSubmissionResult {
        return persistCompile(
            compile = compile,
            automationId = newAutomationId(),
            priority = 0,
            expectedAutomationFingerprint = null,
        )
    }

    /**
     * Apre una bozza di modifica della versione approvata corrente (D5). La regola NON viene messa
     * in pausa: resta com'è e continua a scattare finché l'utente non arma la modifica; l'arm la
     * sostituisce in modo atomico, solo se è ancora la versione su cui la bozza si basava.
     */
    suspend fun submitEdit(
        compile: CompileResult,
        automationId: AutomationId,
        expectedFingerprint: ApprovalFingerprint,
    ): DraftSubmissionResult {
        val current = automations.get(automationId)
            ?: return DraftSubmissionResult.Rejected("automation_missing")
        val fingerprint = current.approvalFingerprint
            ?: return DraftSubmissionResult.Rejected("automation_not_approved")
        if (fingerprint != expectedFingerprint) {
            return DraftSubmissionResult.Rejected("automation_stale")
        }
        if (current.status !in setOf(AutomationStatus.ARMED, AutomationStatus.DISABLED)) {
            return DraftSubmissionResult.Rejected("automation_not_editable")
        }
        return persistCompile(
            compile = compile,
            automationId = current.id,
            priority = current.priority,
            expectedAutomationFingerprint = expectedFingerprint,
        )
    }

    /** Sostituisce esattamente la revisione di bozza mostrata all'utente; un cambio concorrente
     * torna [DraftSubmissionResult.Conflict] e non viene mai approvato implicitamente. */
    suspend fun submitRevision(
        compile: CompileResult,
        id: DraftId,
        expectedRevision: Long,
    ): DraftSubmissionResult {
        val metaError = compile.metaError
        if (metaError != null) return DraftSubmissionResult.NoDraft(compile.reply, metaError)
        val replacement = compile.draft?.let(SolarTriggerLocation::withoutModelLocation)
            ?: return DraftSubmissionResult.NoDraft(compile.reply, "compile_without_draft")
        val current = drafts.get(id)
            ?: return DraftSubmissionResult.Conflict(currentRevision = null)
        if (current.revision != expectedRevision) {
            return DraftSubmissionResult.Conflict(current.revision)
        }
        return when (
            val result = drafts.revise(
                id = id,
                expectedRevision = expectedRevision,
                draft = replacement,
                priority = current.priority,
                atMillis = nowMillis(),
            )
        ) {
            is DraftWriteResult.Saved -> {
                val review = review(result.snapshot.id)
                    ?: return DraftSubmissionResult.Rejected("draft_missing_after_save")
                DraftSubmissionResult.Ready(review, compile.reply)
            }
            is DraftWriteResult.Conflict -> DraftSubmissionResult.Conflict(result.currentRevision)
            is DraftWriteResult.Rejected -> DraftSubmissionResult.Rejected(result.code)
        }
    }

    private suspend fun persistCompile(
        compile: CompileResult,
        automationId: AutomationId,
        priority: Int,
        expectedAutomationFingerprint: ApprovalFingerprint?,
    ): DraftSubmissionResult {
        val metaError = compile.metaError
        if (metaError != null) {
            return DraftSubmissionResult.NoDraft(compile.reply, metaError)
        }
        val draft = compile.draft?.let(SolarTriggerLocation::withoutModelLocation)
            ?: return DraftSubmissionResult.NoDraft(compile.reply, "compile_without_draft")
        return when (
            val result = drafts.create(
                NewDraft(
                    id = newDraftId(),
                    automationId = automationId,
                    draft = draft,
                    createdBy = CreatedBy.LLM,
                    priority = priority,
                    atMillis = nowMillis(),
                    expectedAutomationFingerprint = expectedAutomationFingerprint,
                ),
            )
        ) {
            is DraftWriteResult.Saved -> {
                val review = review(result.snapshot.id)
                    ?: return DraftSubmissionResult.Rejected("draft_missing_after_save")
                DraftSubmissionResult.Ready(review, compile.reply)
            }
            is DraftWriteResult.Conflict -> DraftSubmissionResult.Conflict(result.currentRevision)
            is DraftWriteResult.Rejected -> DraftSubmissionResult.Rejected(result.code)
        }
    }

    suspend fun review(id: DraftId): ApprovalFlowReview? {
        val base = approvals.review(id) ?: return null
        val capabilityIssues = capabilityIssues(base.snapshot)
        val appIssues = missingAppIssues(base.snapshot) + systemFreezeIssues(base.snapshot) +
            unverifiableNfcIssues(base.snapshot) + userModeIssues(base.snapshot) + missingSecretIssues(base.snapshot)
        val queryReport = if (capabilityIssues.any { it.severity == Severity.ERROR }) {
            StateQueryProbeReport()
        } else {
            stateQueryReport(base.snapshot)
        }
        val candidate = base.snapshot.pendingAutomation()
        val active = automations.all().filter {
            it.status == AutomationStatus.ARMED && it.enabled
        }
        val conflictWarnings = conflicts.detect(active + candidate).filter {
            candidate.id in it.automationIds
        }
        return ApprovalFlowReview(
            draft = DraftReview(
                base.snapshot,
                (base.issues + capabilityIssues + appIssues + queryReport.issues).distinct(),
            ),
            conflicts = conflictWarnings,
            verifiedStateQueries = queryReport.verified,
        )
    }

    suspend fun arm(
        id: DraftId,
        expectedRevision: Long,
        expectedFingerprint: ApprovalFingerprint,
    ): FlowArmResult {
        var currentReview = review(id) ?: return FlowArmResult.Missing
        if (currentReview.draft.snapshot.revision != expectedRevision) {
            return FlowArmResult.Stale(currentReview.draft.snapshot.revision)
        }
        if (currentReview.draft.snapshot.fingerprint != expectedFingerprint) {
            return FlowArmResult.IntegrityFailure
        }
        currentReview.validationFailure()?.let {
            return rejectValidation(
                currentReview.draft.snapshot.automationId,
                it.issues,
            )
        }

        var snapshot = currentReview.draft.snapshot
        // Geofence «qui» e alba/tramonto (0.4.1) si risolvono allo stesso modo: la posizione del
        // telefono si legge ora, si scrive nella bozza e l'impronta approvata la include.
        // 0.8: anche il trigger di fine di una regola-intervallo (stessa lettura: inizio e fine sulla stessa area).
        val locationTrigger = snapshot.draft.trigger
        val exitLocationTrigger = snapshot.draft.exit?.trigger
        if (needsCurrentLocation(locationTrigger) || exitLocationTrigger?.let(::needsCurrentLocation) == true) {
            val resolved = currentLocation() ?: return FlowArmResult.LocationUnavailable
            val revisedDraft = snapshot.draft.copy(
                trigger = if (needsCurrentLocation(locationTrigger)) {
                    withCurrentLocation(locationTrigger, resolved)
                } else {
                    locationTrigger
                },
                exit = snapshot.draft.exit?.let { exit ->
                    if (needsCurrentLocation(exit.trigger)) exit.copy(trigger = withCurrentLocation(exit.trigger, resolved)) else exit
                },
            )
            when (
                val revised = drafts.revise(
                    id = snapshot.id,
                    expectedRevision = snapshot.revision,
                    draft = revisedDraft,
                    priority = snapshot.priority,
                    atMillis = nowMillis(),
                )
            ) {
                is DraftWriteResult.Saved -> snapshot = revised.snapshot
                is DraftWriteResult.Conflict -> return revised.currentRevision?.let(FlowArmResult::Stale)
                    ?: FlowArmResult.Missing
                is DraftWriteResult.Rejected -> return FlowArmResult.IntegrityFailure
            }
            currentReview = review(id) ?: return FlowArmResult.Missing
            if (currentReview.draft.snapshot.revision != snapshot.revision ||
                currentReview.draft.snapshot.fingerprint != snapshot.fingerprint
            ) return FlowArmResult.IntegrityFailure
            currentReview.validationFailure()?.let {
                return rejectValidation(
                    currentReview.draft.snapshot.automationId,
                    it.issues,
                )
            }
        }

        // 0.8: tag NFC «da leggere all'attivazione»: stesso percorso della posizione. Il tag letto entra nella
        // bozza e nell'impronta approvata; il modello non lo vede mai.
        val tagTrigger = snapshot.draft.trigger
        if (tagTrigger is Trigger.NfcTag && tagTrigger.resolveTag) {
            val read = try {
                nfcTags.read()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                NfcTagReadResult.Cancelled
            }
            val tagId = (read as? NfcTagReadResult.Read)?.tagId ?: return FlowArmResult.NfcTagNotRead(read)
            val revisedDraft = snapshot.draft.copy(trigger = tagTrigger.copy(tagId = tagId, resolveTag = false))
            when (
                val revised = drafts.revise(
                    id = snapshot.id,
                    expectedRevision = snapshot.revision,
                    draft = revisedDraft,
                    priority = snapshot.priority,
                    atMillis = nowMillis(),
                )
            ) {
                is DraftWriteResult.Saved -> snapshot = revised.snapshot
                is DraftWriteResult.Conflict -> return revised.currentRevision?.let(FlowArmResult::Stale)
                    ?: FlowArmResult.Missing
                is DraftWriteResult.Rejected -> return FlowArmResult.IntegrityFailure
            }
            currentReview = review(id) ?: return FlowArmResult.Missing
            if (currentReview.draft.snapshot.revision != snapshot.revision ||
                currentReview.draft.snapshot.fingerprint != snapshot.fingerprint
            ) return FlowArmResult.IntegrityFailure
            currentReview.validationFailure()?.let {
                return rejectValidation(
                    currentReview.draft.snapshot.automationId,
                    it.issues,
                )
            }
        }

        return when (
            val result = approvals.arm(
                snapshot.id,
                snapshot.revision,
                snapshot.fingerprint,
            )
        ) {
            is ApprovalResult.Armed -> finalizeRegistration(result.automation)
            ApprovalResult.Missing -> FlowArmResult.Missing
            is ApprovalResult.Stale -> FlowArmResult.Stale(result.currentRevision)
            is ApprovalResult.ValidationFailed ->
                rejectValidation(snapshot.automationId, result.issues)
            ApprovalResult.PolicyUnavailable -> FlowArmResult.PolicyUnavailable
            ApprovalResult.IntegrityFailure -> FlowArmResult.IntegrityFailure
            ApprovalResult.AutomationConflict -> FlowArmResult.AutomationConflict
        }
    }

    private suspend fun capabilityIssues(snapshot: PendingDraft): List<ValidationIssue> {
        val policy = try {
            capabilities.current()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return listOf(
                ValidationIssue(
                    Severity.ERROR,
                    "capability_policy_unavailable",
                    "Impossibile verificare le capacità correnti del dispositivo",
                ),
            )
        }
        // Anche i lettori delle variabili P4: senza, una regola che legge lo stato con un lettore non
        // disponibile si armava e poi veniva bloccata a ogni scatto (trovato dalla suite e2e 0.6.0).
        val required = CapabilityRequirements.derive(snapshot.draft)
        val missing = required - policy.availableCapabilities
        return missing.sorted().map { capability ->
            if (capability in policy.transientlyUnavailableCapabilities) {
                ValidationIssue(
                    Severity.WARNING,
                    "capability_temporarily_unavailable",
                    "Capacità temporaneamente non disponibile: $capability",
                    detail = capability,
                )
            } else {
                ValidationIssue(
                    Severity.ERROR,
                    "capability_unavailable",
                    "Capacità non disponibile in questa fase: $capability",
                    detail = capability,
                )
            }
        }
    }

    /**
     * 0.7.0: una regola che nomina un'app non installata non può funzionare, ma non è pericolosa: WARNING
     * `app_not_installed` con il package in `detail`, uno per package. Se il controllo fallisce non si avvisa.
     */
    private suspend fun missingAppIssues(snapshot: PendingDraft): List<ValidationIssue> {
        val packages = AppPackages.packagesToCheck(snapshot.draft.trigger, snapshot.draft.actions, snapshot.draft.exit)
        if (packages.isEmpty()) return emptyList()
        val missing = try {
            installedPackages.missing(packages)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return emptyList()
        }
        return packages.filter { it in missing }.map { pkg ->
            ValidationIssue(
                Severity.WARNING,
                "app_not_installed",
                "App non installata su questo telefono: $pkg",
                detail = pkg,
            )
        }
    }

    /**
     * 0.8: prima di Android 15 una scansione NFC non si può verificare (vedi `NfcScanVerification`), quindi una
     * regola `nfc_tag` non avvierà mai shell né macro sullo schermo: lo si dice prima dell'attivazione, come
     * WARNING `nfc_scan_unverifiable`. Le altre azioni partono normalmente.
     */
    private fun unverifiableNfcIssues(snapshot: PendingDraft): List<ValidationIssue> {
        // 0.8: un tag che chiude una regola-intervallo vale per le azioni di fine.
        val draft = snapshot.draft
        val startGated = draft.trigger is Trigger.NfcTag && draft.actions.any { it.containsShellOrMacro() }
        val endGated = draft.exit?.let { exit ->
            exit.trigger is Trigger.NfcTag && exit.actions.any { it.containsShellOrMacro() }
        } == true
        val gated = startGated || endGated
        if (!gated) return emptyList()
        if (runCatching(nfcScansVerifiable).getOrDefault(false)) {
            // Android 15+: la prova c'è solo se il servizio NFC condivide la sua identità con l'activity
            // (`ComponentCaller.getUid`); se non lo fa la scansione resta non verificata. Lo si dice.
            return listOf(
                ValidationIssue(
                    Severity.WARNING,
                    "nfc_scan_verified_only",
                    "Shell e macro partono solo se il telefono prova che la lettura viene dal suo servizio NFC",
                ),
            )
        }
        return listOf(
            ValidationIssue(
                Severity.WARNING,
                "nfc_scan_unverifiable",
                "Su questo telefono una scansione NFC non si verifica: shell e macro non partiranno",
            ),
        )
    }

    private fun Action.containsShellOrMacro(): Boolean = when (this) {
        is Action.RunShell, is Action.UiSteps -> true
        is Action.If -> then.any { it.containsShellOrMacro() } || orElse.any { it.containsShellOrMacro() }
        is Action.While -> body.any { it.containsShellOrMacro() }
        else -> false
    }

    /**
     * 0.8: una regola che nomina un segreto non salvato non può funzionare: ERROR `secret_missing` col nome
     * in `detail`, uno per nome, quindi non si arma. Se la cassaforte non si legge, fallisce chiusa: ogni
     * nome è dato per mancante.
     */
    private suspend fun missingSecretIssues(snapshot: PendingDraft): List<ValidationIssue> {
        val used = SecretPolicy.namesUsedBy(snapshot.draft)
        if (used.isEmpty()) return emptyList()
        val saved = try {
            savedSecrets()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptySet()
        }
        return used.filter { it !in saved }.map { name ->
            ValidationIssue(
                Severity.ERROR,
                "secret_missing",
                "Segreto non salvato su questo telefono: $name",
                detail = name,
            )
        }
    }

    /**
     * 0.7.2: congelare un'app di sistema (preinstallata) può togliere al telefono qualcosa che gli serve, ma
     * è anche il modo legittimo di spegnere le app superflue del produttore: WARNING
     * `app_control_freeze_system` con il package in `detail`, uno per package, mai un blocco. Se il
     * controllo fallisce non si avvisa.
     */
    private suspend fun systemFreezeIssues(snapshot: PendingDraft): List<ValidationIssue> {
        val frozen = AppPackages.slotsByAction(snapshot.draft.trigger, snapshot.draft.actions, snapshot.draft.exit).entries
            .sortedBy { it.value }
            .mapNotNull { (action, _) -> (action as? Action.AppControl)?.takeIf { it.op == AppControlOp.FREEZE }?.pkg }
            .distinct()
        if (frozen.isEmpty()) return emptyList()
        val system = try {
            installedPackages.systemApps(frozen)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return emptyList()
        }
        return frozen.filter { it in system }.map { pkg ->
            ValidationIssue(
                Severity.WARNING,
                "app_control_freeze_system",
                "La regola congela un'app di sistema: $pkg",
                detail = pkg,
            )
        }
    }

    /**
     * 0.8: ogni modalità nominata dalla regola (trigger, condizioni, `set_user_mode`) deve esistere adesso,
     * senza maiuscole. Una per nome mancante, con il nome in `detail`. Se l'elenco non si legge: ERROR anche lì.
     */
    private suspend fun userModeIssues(snapshot: PendingDraft): List<ValidationIssue> {
        val used = UserModePolicy.modesUsedBy(snapshot.draft)
        if (used.isEmpty()) return emptyList()
        val existing = try {
            userModes.names()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return listOf(
                ValidationIssue(Severity.ERROR, "user_mode_unavailable", "Impossibile leggere l'elenco delle modalità"),
            )
        }
        return used.filter { name -> existing.none { UserModePolicy.same(it, name) } }
            .distinctBy(UserModePolicy::key)
            .map { name ->
                ValidationIssue(
                    Severity.ERROR,
                    "user_mode_unknown",
                    "Modalità inesistente: $name",
                    detail = name,
                )
            }
    }

    private suspend fun stateQueryReport(snapshot: PendingDraft): StateQueryProbeReport {
        val issues = mutableListOf<ValidationIssue>()
        val verified = mutableListOf<StateQueryProbeEvidence>()
        val requests = buildList {
            snapshot.draft.conditions?.stateComparisons().orEmpty().forEach { condition ->
                add(StateQueryProbeRequest(condition.query, condition.valueType))
            }
            // 0.8: anche le azioni di fine di una regola-intervallo.
            snapshot.draft.allActions.filterIsInstance<Action.InvokeLlmV2>().forEach { action ->
                action.stateContext.forEach { context ->
                    add(StateQueryProbeRequest(context.query, context.valueType))
                }
            }
        }
        requests.distinctBy { it.query.canonicalId to it.valueType }
            .forEach { request ->
                when (probeStateQuery(request)) {
                    StateQueryProbeResult.AVAILABLE -> verified += StateQueryProbeEvidence(
                        queryId = request.query.canonicalId,
                        family = request.query.family,
                        valueType = request.valueType,
                    )
                    StateQueryProbeResult.UNAVAILABLE -> issues += ValidationIssue(
                            Severity.ERROR,
                            "state_query_unavailable",
                            "Reader non disponibile sul dispositivo: ${request.query.family.wireName}",
                            detail = request.query.family.wireName,
                        )
                    StateQueryProbeResult.TYPE_MISMATCH -> issues += ValidationIssue(
                            Severity.ERROR,
                            "state_query_type_mismatch",
                            "Il reader non restituisce il tipo dichiarato: ${request.valueType.name.lowercase()}",
                            detail = request.valueType.name.lowercase(),
                        )
                }
            }
        return StateQueryProbeReport(issues = issues, verified = verified)
    }

    private suspend fun probeStateQuery(request: StateQueryProbeRequest) =
        try {
            stateQueries.probe(request)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            StateQueryProbeResult.UNAVAILABLE
        }

    private fun needsCurrentLocation(trigger: Trigger): Boolean = when (trigger) {
        is Trigger.Geofence -> trigger.resolveCurrentLocation
        is Trigger.Time -> SolarTriggerLocation.pending(trigger)
        else -> false
    }

    private fun withCurrentLocation(trigger: Trigger, resolved: DeviceLocation): Trigger = when (trigger) {
        is Trigger.Geofence -> trigger.copy(
            lat = resolved.latitude,
            lng = resolved.longitude,
            resolveCurrentLocation = false,
        )
        is Trigger.Time -> SolarTriggerLocation.freeze(trigger, resolved)
        else -> trigger
    }

    private suspend fun currentLocation(): DeviceLocation? = try {
        location.current()?.takeIf(DeviceLocation::valid)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private suspend fun finalizeRegistration(automation: Automation): FlowArmResult {
        // Lifecycle (task #31-B): la transizione in ARMED è già persistita dall'approvazione.
        // Registrata PRIMA del registrar così un eventuale disable immediato (one-shot) o un
        // ARM_FAILED successivo restano in ordine cronologico nel log.
        recordAudit(
            AuditEvent(
                automation.id,
                AuditKind.RULE_ARMED,
                nowMillis(),
                detail = "approval",
            ),
        )
        val registered = withContext(NonCancellable) {
            runCatching { registrar.register(automation) }.getOrDefault(false)
        }
        if (!registered) {
            withContext(NonCancellable) {
                automation.approvalFingerprint?.let { fingerprint ->
                    automations.disableIfApproved(automation.id, fingerprint)
                }
                // Il registrar restituisce solo un Boolean: il motivo granulare (scheduling, capability)
                // viene loggato dal coordinator; qui registriamo il fallimento d'arm a monte.
                recordAudit(
                    AuditEvent(
                        automation.id,
                        AuditKind.ARM_FAILED,
                        nowMillis(),
                        detail = "registrar_failed",
                    ),
                )
            }
            currentCoroutineContext().ensureActive()
            return FlowArmResult.RegistrationFailed(automation)
        }
        currentCoroutineContext().ensureActive()
        return FlowArmResult.Armed(automation)
    }

    private fun ApprovalFlowReview.validationFailure(): FlowArmResult.ValidationFailed? {
        val errors = draft.issues.filter { it.severity == Severity.ERROR }
        return errors.takeIf(List<ValidationIssue>::isNotEmpty)?.let(FlowArmResult::ValidationFailed)
    }

    /** Registra VALIDATION_REJECTED coi soli `code` (vocabolario chiuso) e restituisce l'esito. */
    private suspend fun rejectValidation(
        automationId: AutomationId,
        issues: List<ValidationIssue>,
    ): FlowArmResult.ValidationFailed {
        recordAudit(
            AuditEvent(
                automationId,
                AuditKind.VALIDATION_REJECTED,
                nowMillis(),
                detail = issues.joinToString(",") { it.code },
            ),
        )
        return FlowArmResult.ValidationFailed(issues)
    }

    private suspend fun recordAudit(event: AuditEvent) {
        try {
            audit.record(event)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Il logging non deve cambiare l'esito dell'arm.
        }
    }
}

private data class StateQueryProbeReport(
    val issues: List<ValidationIssue> = emptyList(),
    val verified: List<StateQueryProbeEvidence> = emptyList(),
)
