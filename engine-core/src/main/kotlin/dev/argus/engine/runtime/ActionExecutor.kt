// ActionExecutor.kt
package dev.argus.engine.runtime
import dev.argus.engine.model.Action
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.ApprovalFingerprint

data class FireContext(
    val event: TriggerEvent,
    val state: DeviceState,
    val automationId: AutomationId,
    /** Firma della revisione approvata che ha generato questa esecuzione. */
    val approvalFingerprint: ApprovalFingerprint,
    val eventId: TriggerEventId,
    val executionId: ExecutionId,
    /** Ordinale runtime univoco; nelle regole flat coincide con l'indice nello snapshot. */
    val actionIndex: Int,
    val priority: Int = 0,
    /** Path P4 user-readable; per le regole flat coincide con l'indice one-based. */
    val actionPath: String = (actionIndex + 1).toString(),
    /** La parte della regola che sta eseguendo: con [SpanPhase.EXIT] l'azione è fra quelle di fine. */
    val phase: SpanPhase = SpanPhase.START,
) {
    init {
        require(actionIndex >= 0) { "actionIndex non può essere negativo" }
        ActionPath(actionPath)
    }
}

sealed interface ActionResult {
    /** Azione deterministica completata in modo sincrono. */
    data object Success : ActionResult
    /**
     * Azione completata, con un dettaglio non sensibile che il Log mostra accanto all'esito (per ora il
     * nome del file di uno screenshot). Viaggia nel journal come codice (`snake_case`, al massimo 64
     * caratteri, nessun testo libero) e conta come [Success] in ogni esito e contatore.
     */
    data class SuccessWithDetail(val detailCode: String) : ActionResult {
        init {
            require(DETAIL_CODE.matches(detailCode)) { "detailCode non valido" }
        }

        private companion object {
            val DETAIL_CODE = Regex("^[a-z][a-z0-9_]{0,63}$")
        }
    }
    /** Azione GENERATIVA accodata nella lane async (spec §6/C3): execute() NON deve bloccare
     *  10-30 s; l'esito reale della lane viene riportato all'AuditSink. */
    data object Submitted : ActionResult
    data class Failure(val reason: String) : ActionResult
}

fun interface ActionExecutor { suspend fun execute(action: Action, ctx: FireContext): ActionResult }

/**
 * Boundary opzionale P4 per foglie già interpolate. Un'implementazione Android che accetta
 * [ResolvedProgramAction.runtimeData] deve mantenerli fuori dalle istruzioni di sistema; inoltre
 * deve restituire output concreto per le azioni con captureAs, mai soltanto SUBMITTED.
 */
fun interface ResolvedActionExecutor {
    suspend fun execute(action: ResolvedProgramAction, context: FireContext): ProgramActionResult
}
