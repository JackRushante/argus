package dev.argus.automation

import dev.argus.automation.base.AndroidBaseActionExecutor
import dev.argus.automation.base.AndroidSystemActionExecutor
import dev.argus.automation.http.HttpRequestExecutor
import dev.argus.automation.notification.NotificationActionGateway
import dev.argus.automation.notification.NotificationReplyDelivery
import dev.argus.automation.notification.NotificationReplyGateway
import dev.argus.automation.notification.NotificationReplyRequest
import dev.argus.automation.privileged.PrivilegedActionRunner
import dev.argus.automation.screen.UiStepsRunner
import dev.argus.automation.telephony.ScreenCallDecisionLog
import dev.argus.automation.telephony.TelephonyActionRunner
import dev.argus.device.DeviceController
import dev.argus.device.DeviceToolException
import dev.argus.device.DirectSettings
import dev.argus.device.DirectWriteResult
import dev.argus.device.RingerMode
import dev.argus.engine.brain.ActResult
import dev.argus.engine.model.Action
import dev.argus.engine.model.ClipboardExtract
import dev.argus.engine.model.DndMode
import dev.argus.engine.model.FeatureGates
import dev.argus.engine.model.GenerativeAction
import dev.argus.engine.model.NotificationActionPolicy
import dev.argus.engine.model.SettingNamespace
import dev.argus.engine.model.WriteSettingPolicy
import dev.argus.engine.runtime.ActionExecutor
import dev.argus.engine.runtime.ActionResult
import dev.argus.engine.runtime.FireContext
import dev.argus.engine.runtime.ProgramActionResult
import dev.argus.engine.runtime.ResolvedActionExecutor
import dev.argus.engine.runtime.ResolvedProgramAction
import dev.argus.engine.runtime.RuntimeDataBinding
import dev.argus.engine.runtime.StoredModeActions
import dev.argus.engine.runtime.TriggerEvent
import dev.argus.engine.safety.ReplyChannels
import dev.argus.engine.safety.StaticShellSafety
import dev.argus.shizuku.ShizukuShellException
import kotlinx.coroutines.CancellationException

/** 0.8: un `ask` arrivato all'esecutore delle foglie (fuori dal programma che lo pone): mai eseguito. */
internal const val ASK_OUTSIDE_PROGRAM = "ask_outside_program"

/** Boundary Android per le notifiche prodotte da una regola. */
fun interface AutomationNotifier {
    suspend fun show(title: String, text: String, context: FireContext)
}

/**
 * La lane accoda il lavoro generativo. `trySubmit` NON è suspend: impedisce all'executor
 * deterministico (sink v1 reply/notifica) di attendere la chiamata LLM — l'esito viaggia via
 * SubmittedActionJournal.
 *
 * [submitAndAwait] è invece il canale RISOLTO P4-D2 (capture): sospende finché il modello risponde,
 * passando il dato runtime TAINTED SOLO in [runtimeData] (mai concatenato al goal) verso
 * `brain.actResolved`. È l'unica via per cui una foglia generativa con `captureAs` ottiene testo
 * concreto; l'executor NON deve mai chiamare il brain direttamente scavalcando la lane. Default
 * fail-closed così i fake trySubmit-only del test non devono implementarlo.
 */
fun interface GenerativeLane {
    fun trySubmit(context: FireContext, action: GenerativeAction): Boolean

    suspend fun submitAndAwait(
        context: FireContext,
        action: Action.InvokeLlm,
        runtimeData: List<RuntimeDataBinding>,
    ): ActResult = ActResult(text = null, metaError = "generative_lane_unavailable")
}

class ShizukuActionExecutor(
    private val tools: DeviceController,
    private val notifier: AutomationNotifier,
    private val generativeLane: GenerativeLane,
    private val replies: NotificationReplyGateway,
    private val clipboard: ClipboardCopier,
    private val staticShell: StaticShellRunner = StaticShellRunner { _, _ ->
        ActionResult.Failure("shell_unavailable")
    },
    /**
     * Identità autorizzate a innescare la shell già approvata. Default **vuoto**: un caller che
     * dimentica di cablare la whitelist ottiene il comportamento chiuso, mai quello aperto.
     */
    private val whitelistedIds: suspend () -> Set<String> = { emptySet() },
    /**
     * Executor delle azioni BASE con API Android normali (decision record §7.3). Quando presente,
     * DND/Ringer/LaunchApp/OpenUrl NON passano più dallo shell Shizuku. Default **null**: finché il
     * DI non lo cabla (tier base attivo), il comportamento resta quello legacy via [tools].
     */
    private val baseActions: AndroidBaseActionExecutor? = null,
    /**
     * Vero quando Shizuku è vivo e concesso. Le azioni **activity-launch** (sveglia/timer/schermate
     * impostazioni/app/URL) partono da un Intent `startActivity`, che Android 14+/OEM **bloccano da
     * background** (caveat BAL): da un'automazione l'Intent BASE fallisce. Quando Shizuku è pronto le
     * instradiamo su `am start` privilegiato (identità shell, esente dal blocco) così funzionano anche
     * da background. Default **false**: senza segnale si resta sul percorso BASE (foreground-only).
     */
    private val shizukuReady: () -> Boolean = { false },
    /**
     * 0.4.1: lettura ad alta voce, tasti multimediali, luminosità e rotazione (API Android normali,
     * nessuno Shizuku). Default **null**: senza, falliscono pulite con `base_executor_unavailable`.
     */
    private val systemActions: AndroidSystemActionExecutor? = null,
    /** 0.4.1: chiamate HTTP. Default **null**: senza, `base_executor_unavailable`. */
    private val httpRequests: HttpRequestExecutor? = null,
    /**
     * 0.5.0: scrittura diretta delle impostazioni (permessi permanenti). Usata da `write_setting`
     * SOLO quando nessun backend privilegiato è pronto ([shizukuReady] falso): con Shizuku o root
     * attivi il comportamento non cambia. Default **null**: senza, resta il solo percorso privilegiato.
     */
    private val directSettings: DirectSettings? = null,
    /**
     * 0.5.1: azioni privilegiate tipizzate (controllo app, aereo, posizione, NFC, risparmio energetico,
     * blocco schermo, screenshot, permessi). Default **null**: senza, falliscono con
     * `shizuku_unavailable`, mai su un percorso alternativo.
     */
    private val privilegedActions: PrivilegedActionRunner? = null,
    /**
     * 0.5.1: macro sullo schermo (`ui_steps`) via servizio di Accessibilità. Default **null**: senza,
     * `base_executor_unavailable`. L'apertura dell'app indicata da `pkg` passa dallo stesso percorso di
     * `launch_app` (Shizuku, intent o notifica «Tocca per aprire»).
     */
    private val uiSteps: UiStepsRunner? = null,
    /** 0.8: `send_sms`, `call_number`, `send_intent`. Default **null**: senza, `base_executor_unavailable`. */
    private val telephony: TelephonyActionRunner? = null,
    /** 0.8: decisioni del filtro chiamate, lette dalla foglia `screen_call`. */
    private val screenDecisions: ScreenCallDecisionLog? = null,
    /**
     * 0.8: `notification_action` (chiudi, posticipa, premi un pulsante) attraverso il listener delle
     * notifiche. Default **null**: senza, `notification_action_unavailable`.
     */
    private val notificationActions: NotificationActionGateway? = null,
    /**
     * 0.8: `set_stored` e `set_user_mode` (database di Argus, nessun privilegio). Default **null**: senza,
     * falliscono con `base_executor_unavailable`.
     */
    private val storedModes: StoredModeActions? = null,
) : ActionExecutor, ResolvedActionExecutor {
    override suspend fun execute(
        action: ResolvedProgramAction,
        context: FireContext,
    ): ProgramActionResult = try {
        when (val leaf = action.action) {
            is Action.RunShell -> if (leaf.captureAs != null) {
                if (!StaticShellSafety.allows(context.event, whitelistedIds())) {
                    ProgramActionResult(ActionResult.Failure("shell_external_trigger"))
                } else if (!shizukuReady()) {
                    // La shell è l'ULTIMA SPIAGGIA e gira solo privilegiata: senza Shizuku pronto
                    // fallisce tipizzata ("shizuku_unavailable") invece di esplodere in un
                    // IllegalStateException degradato a "action_failed" generico.
                    ProgramActionResult(ActionResult.Failure("shizuku_unavailable"))
                } else {
                    staticShell.runCaptured(leaf.cmd, context)
                }
            } else {
                ProgramActionResult(execute(leaf, context))
            }
            // Foglia generativa P4 sincrona: la stessa lane gestisce capture e consegna, con
            // revalidazione pre/post, budget e framing runtime.
            is Action.InvokeLlm ->
                executeProgramGenerative(leaf, action.runtimeData, context)
            // Il compilatore/validator rifiuta InvokeLlmV2 nei programmi P4 finché non esiste un
            // contratto actResolvedV2. Questa è l'ultima difesa per snapshot legacy/manomessi.
            is Action.InvokeLlmV2 ->
                ProgramActionResult(ActionResult.Failure("p4_invoke_llm_v2_unsupported"))
            // 0.8: SET conserva le etichette del template riempito, che solo la foglia risolta conosce.
            is Action.SetStored -> ProgramActionResult(
                storedModes?.setStored(action, context) ?: ActionResult.Failure("base_executor_unavailable"),
            )
            // 0.8: la risposta catturata torna all'interprete, che la etichetta TAINTED (mai nel journal).
            is Action.HttpRequest -> if (leaf.captureAs != null && !FeatureGates.blocks(leaf)) {
                httpRequests?.run(leaf)
                    ?.let { ProgramActionResult(it.result, capturedText = it.captured) }
                    ?: ProgramActionResult(ActionResult.Failure("base_executor_unavailable"))
            } else {
                ProgramActionResult(execute(leaf, context))
            }
            else -> ProgramActionResult(execute(leaf, context))
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: DeviceToolException) {
        ProgramActionResult(ActionResult.Failure(error.code))
    } catch (error: ShizukuShellException) {
        ProgramActionResult(ActionResult.Failure(error.code))
    } catch (_: IllegalArgumentException) {
        ProgramActionResult(ActionResult.Failure("action_invalid"))
    } catch (_: Exception) {
        ProgramActionResult(ActionResult.Failure("action_failed"))
    }

    override suspend fun execute(action: Action, ctx: FireContext): ActionResult = try {
        when (action) {
            is Action.SetWifi -> success { tools.setWifi(action.on, ctx.executionId, ctx.priority) }
            is Action.SetBluetooth -> success {
                tools.setBluetooth(action.on, ctx.executionId, ctx.priority)
            }
            // Dati mobili: PRIVILEGED puro come i toggle radio (`svc data enable|disable`).
            is Action.SetMobileData -> success {
                tools.setMobileData(action.on, ctx.executionId, ctx.priority)
            }
            // Tema scuro/chiaro: PRIVILEGED puro (`cmd uimode night ...`), come i dati mobili.
            is Action.SetDarkMode -> success {
                tools.setDarkMode(action.mode, ctx.executionId, ctx.priority)
            }
            // Scrittura impostazioni PARAMETRICA: PRIVILEGED puro (nessun fallback base). key/value
            // sono letterali dell'azione approvata; DeviceTools li ri-valida e costruisce argv.
            is Action.WriteSetting -> if (shizukuReady() || directSettings == null) {
                success {
                    tools.writeSetting(
                        action.namespace,
                        action.key,
                        action.value,
                        ctx.executionId,
                        ctx.priority,
                    )
                }
            } else {
                writeSettingDirect(directSettings, action)
            }
            is Action.SetDnd -> setDnd(action.mode, ctx)
            is Action.SetRinger -> {
                val mode = RingerMode.fromEngineValue(action.mode)
                    ?: return ActionResult.Failure("ringer_mode_invalid")
                baseActions?.setRinger(mode)
                    ?: success { tools.setRinger(mode, ctx.executionId, ctx.priority) }
            }
            // Activity-launch: privilegiato `am start` quando Shizuku è pronto (sopravvive al
            // background), altrimenti Intent BASE (foreground) o, senza base, il vecchio percorso tools.
            is Action.LaunchApp -> if (shizukuReady()) {
                success { tools.launchApp(action.pkg, ctx.executionId, ctx.priority) }
            } else {
                baseActions?.launchApp(action.pkg)
                    ?: success { tools.launchApp(action.pkg, ctx.executionId, ctx.priority) }
            }
            is Action.OpenUrl -> if (shizukuReady()) {
                success { tools.openUrl(action.url, ctx.executionId, ctx.priority) }
            } else {
                baseActions?.openUrl(action.url)
                    ?: success { tools.openUrl(action.url, ctx.executionId, ctx.priority) }
            }
            is Action.ShowNotification -> success {
                notifier.show(action.title, action.text, ctx)
            }
            // Le azioni UI non appartengono a questa fase: non eseguirle soltanto perché il
            // gateway privilegiato sa materialmente inviare input.
            is Action.Tap,
            is Action.InputText,
            -> ActionResult.Failure("unsupported_phase")

            is Action.WhatsAppReply -> staticReply(action.text, ctx, ReplyChannels::isWhatsApp)

            // Ultima linea dopo validator e FirePolicy: l'identità si verifica sull'evento
            // realmente arrivato, non su quella dichiarata nella regola.
            is Action.RunShell -> if (!StaticShellSafety.allows(ctx.event, whitelistedIds())) {
                ActionResult.Failure("shell_external_trigger")
            } else if (!shizukuReady()) {
                // Ultima spiaggia + privilegio: se Shizuku non è pronto la shell non parte,
                // e lo dice con un codice parlante invece del generico "action_failed".
                ActionResult.Failure("shizuku_unavailable")
            } else {
                staticShell.run(action.cmd, ctx)
            }

            // Clipboard: locale, senza privilegi; il payload arriva dall'evento del trigger.
            is Action.CopyToClipboard -> if (action.extract == ClipboardExtract.OTP) {
                clipboard.copyOtp(ctx.event)
            } else {
                clipboard.copy(ctx.event, action.extractionRegex)
            }
            // Clipboard letterale: la stringa è già risolta dall'engine, nessun trigger richiesto.
            is Action.CopyText -> clipboard.copyLiteral(action.text)

            // Sveglia/timer: privilegiato `am start` quando Shizuku è pronto (unica via affidabile da
            // background, caveat BAL), altrimenti Intent AlarmClock BASE (permesso normal SET_ALARM,
            // solo foreground). Senza né Shizuku né base executor: fallimento pulito.
            is Action.SetAlarm -> if (shizukuReady()) {
                success { tools.setAlarm(action.hour, action.minute, action.label, action.skipUi, ctx.executionId, ctx.priority) }
            } else {
                baseActions?.setAlarm(action.hour, action.minute, action.label, action.skipUi)
                    ?: ActionResult.Failure("base_executor_unavailable")
            }
            is Action.SetTimer -> if (shizukuReady()) {
                success { tools.setTimer(action.seconds, action.label, action.skipUi, ctx.executionId, ctx.priority) }
            } else {
                baseActions?.setTimer(action.seconds, action.label, action.skipUi)
                    ?: ActionResult.Failure("base_executor_unavailable")
            }

            // Manager/Intent BASE (S4): volume/torcia/schermata impostazioni/vibrazione. Base-only:
            // senza base executor falliscono pulito, non toccano mai lo shell privilegiato.
            is Action.SetVolume -> baseActions?.setVolume(action.stream, action.level)
                ?: ActionResult.Failure("base_executor_unavailable")
            is Action.SetFlashlight -> baseActions?.setFlashlight(action.on)
                ?: ActionResult.Failure("base_executor_unavailable")
            // Activity-launch come sveglia: privilegiato quando Shizuku è pronto, Intent BASE altrimenti.
            is Action.OpenSettingsScreen -> if (shizukuReady()) {
                success { tools.openSettingsScreen(action.screen, action.pkg, ctx.executionId, ctx.priority) }
            } else {
                baseActions?.openSettingsScreen(action.screen, action.pkg)
                    ?: ActionResult.Failure("base_executor_unavailable")
            }
            is Action.Vibrate -> baseActions?.vibrate(action.durationMs)
                ?: ActionResult.Failure("base_executor_unavailable")

            // 0.4.1: azioni senza Shizuku. Base-only: senza l'esecutore dedicato falliscono pulite.
            is Action.Speak -> systemActions?.speak(action.text)
                ?: ActionResult.Failure("base_executor_unavailable")
            is Action.MediaControl -> systemActions?.mediaControl(action.command)
                ?: ActionResult.Failure("base_executor_unavailable")
            is Action.SetBrightness -> systemActions?.setBrightness(action.level, action.auto)
                ?: ActionResult.Failure("base_executor_unavailable")
            is Action.SetRotation -> systemActions?.setRotation(action.auto)
                ?: ActionResult.Failure("base_executor_unavailable")
            // 0.8: cattura, estrazione e segreti sono dietro i loro FeatureGate (fail-closed se spenti).
            is Action.HttpRequest -> if (FeatureGates.blocks(action)) {
                ActionResult.Failure(FeatureGates.NOT_AVAILABLE_YET)
            } else {
                httpRequests?.execute(action) ?: ActionResult.Failure("base_executor_unavailable")
            }

            // 0.5.1: azioni privilegiate tipizzate. Solo con un backend privilegiato pronto (Shizuku, Sui
            // o root verificato); il runner ripete i controlli sul bersaglio e fa passare tutto da
            // PrivilegedShell. Nessun percorso alternativo.
            is Action.AppControl,
            is Action.SetAirplane,
            is Action.SetLocation,
            is Action.SetNfc,
            is Action.SetBatterySaver,
            is Action.LockScreen,
            is Action.Screenshot,
            is Action.AppPermission,
            -> if (!shizukuReady()) {
                ActionResult.Failure(ShizukuShellException.UNAVAILABLE)
            } else {
                privilegedActions?.execute(action, ctx)
                    ?: ActionResult.Failure(ShizukuShellException.UNAVAILABLE)
            }

            // 0.5.1: la macro sullo schermo ha lo stesso confine della shell sul chi la può far partire
            // (ultima linea dopo validator e FirePolicy: si verifica l'evento realmente arrivato).
            is Action.UiSteps -> if (!StaticShellSafety.allows(ctx.event, whitelistedIds())) {
                ActionResult.Failure("ui_steps_external_trigger")
            } else {
                uiSteps?.run(action) { pkg -> execute(Action.LaunchApp(pkg), ctx) }
                    ?: ActionResult.Failure("base_executor_unavailable")
            }

            // 0.8 scaffold: azioni spente, falliscono chiuse con lo stesso codice del validator. Chi ne
            // implementa una sostituisce la SUA riga con l'esecutore e accende il suo FeatureGate.
            // 0.8: `ask` la pone l'interprete del programma (ProgramQuestions), mai l'esecutore delle foglie.
            is Action.Ask -> ActionResult.Failure(ASK_OUTSIDE_PROGRAM)

            // 0.8: `set_stored` è sempre un programma P4 e passa dalla foglia risolta (sopra): senza le
            // etichette del valore non si scrive niente.
            is Action.SetStored -> ActionResult.Failure("stored_unresolved")

            is Action.SetUserMode -> storedModes?.setUserMode(action, ctx)
                ?: ActionResult.Failure("base_executor_unavailable")

            // 0.8: stessa reply di whatsapp_reply, sulle app di ReplyChannels.NOTIFICATION_REPLY_PACKAGES.
            is Action.NotificationReply -> if (FeatureGates.blocks(action)) {
                ActionResult.Failure(FeatureGates.NOT_AVAILABLE_YET)
            } else {
                staticReply(action.text, ctx, ReplyChannels::isNotificationReplyPackage)
            }

            is Action.NotificationAction -> if (FeatureGates.blocks(action)) {
                ActionResult.Failure(FeatureGates.NOT_AVAILABLE_YET)
            } else {
                notificationAction(action, ctx)
            }

            // 0.8: SMS, chiamate e Intent ricontrollano tutto sul telefono (tetti orari compresi). La chiamata e
            // l'activity seguono la regola degli avvii da background (privilegiato o «Tocca per …»).
            is Action.SendSms -> if (FeatureGates.blocks(action)) {
                ActionResult.Failure(FeatureGates.NOT_AVAILABLE_YET)
            } else {
                telephony?.sendSms(action, ctx) ?: ActionResult.Failure("base_executor_unavailable")
            }

            is Action.CallNumber -> if (FeatureGates.blocks(action)) {
                ActionResult.Failure(FeatureGates.NOT_AVAILABLE_YET)
            } else {
                telephony?.callNumber(action, ctx, shizukuReady()) ?: ActionResult.Failure("base_executor_unavailable")
            }

            is Action.SendIntent -> if (FeatureGates.blocks(action)) {
                ActionResult.Failure(FeatureGates.NOT_AVAILABLE_YET)
            } else {
                telephony?.sendIntent(action, ctx, shizukuReady()) ?: ActionResult.Failure("base_executor_unavailable")
            }

            // La decisione l'ha già presa il filtro chiamate prima dello squillo: qui si dice solo se c'è stata.
            is Action.ScreenCall -> if (FeatureGates.blocks(action)) {
                ActionResult.Failure(FeatureGates.NOT_AVAILABLE_YET)
            } else {
                screenDecisions?.leafResult(ctx.automationId)
                    ?: ActionResult.Failure(ScreenCallDecisionLog.SCREEN_CALL_NOT_APPLIED)
            }

            // `invoke_llm.output` (0.8 scaffold) è dietro il suo FeatureGate.
            is Action.InvokeLlm -> if (FeatureGates.blocks(action)) {
                ActionResult.Failure(FeatureGates.NOT_AVAILABLE_YET)
            } else if (generativeLane.trySubmit(ctx, action)) {
                ActionResult.Submitted
            } else {
                ActionResult.Failure("generative_lane_unavailable")
            }
            is Action.InvokeLlmV2 -> if (generativeLane.trySubmit(ctx, action)) {
                ActionResult.Submitted
            } else {
                ActionResult.Failure("generative_lane_unavailable")
            }

            // I contenitori P4 sono eseguiti dal ProgramInterpreter e non devono mai arrivare al
            // boundary delle foglie. Se succede, il wiring è incoerente e fallisce chiuso.
            is Action.Wait,
            is Action.If,
            is Action.While,
            -> ActionResult.Failure("p4_not_yet_executable")
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: DeviceToolException) {
        ActionResult.Failure(error.code)
    } catch (error: ShizukuShellException) {
        ActionResult.Failure(error.code)
    } catch (_: IllegalArgumentException) {
        ActionResult.Failure("action_invalid")
    } catch (_: Exception) {
        ActionResult.Failure("action_failed")
    }

    /**
     * `write_setting` senza backend privilegiato: scrittura col ContentResolver, possibile solo con i
     * permessi permanenti. Stessa validazione di forma del percorso shell. Senza il permesso l'esito è
     * quello di sempre (`shizuku_unavailable`), per SYSTEM `write_settings_unavailable`.
     */
    private fun writeSettingDirect(settings: DirectSettings, action: Action.WriteSetting): ActionResult {
        if (!WriteSettingPolicy.validKey(action.key) || !WriteSettingPolicy.validValue(action.value)) {
            return ActionResult.Failure("action_invalid")
        }
        return when (settings.write(action.namespace, action.key, action.value)) {
            DirectWriteResult.WRITTEN -> ActionResult.Success
            DirectWriteResult.FAILED -> ActionResult.Failure("settings_write_failed")
            DirectWriteResult.NOT_PERMITTED -> if (action.namespace == SettingNamespace.SYSTEM) {
                ActionResult.Failure("write_settings_unavailable")
            } else {
                ActionResult.Failure(ShizukuShellException.UNAVAILABLE)
            }
        }
    }

    /**
     * Non disturbare: API normali con verifica dello stato (su Android 15+ spegnere da app puo'
     * non toccare la modalita' attivata a mano). Se non e' cambiato e Shizuku e' pronto, ritenta
     * con `cmd notification set_dnd` via shell privilegiata; se resta invariato l'esito e'
     * `dnd_change_not_applied`. Senza tier base resta il solo comando privilegiato.
     */
    private suspend fun setDnd(mode: DndMode, ctx: FireContext): ActionResult {
        val base = baseActions ?: return success { tools.setDnd(mode, ctx.executionId, ctx.priority) }
        val retry: (suspend () -> ActionResult)? = if (shizukuReady()) {
            {
                try {
                    success { tools.setDnd(mode, ctx.executionId, ctx.priority) }
                } catch (error: DeviceToolException) {
                    ActionResult.Failure(error.code)
                } catch (error: ShizukuShellException) {
                    ActionResult.Failure(error.code)
                }
            }
        } else {
            null
        }
        return base.setDnd(mode, retry)
    }

    /**
     * Reply statica: testo approvato nello snapshot e destinatario congelato dal trigger
     * verificato. Il gateway ripete package trusted, key/conversation/event esatti, 1:1 e
     * consumo one-shot: gruppo, handle stale o canale scaduto restano fallimenti tipizzati.
     */
    private fun staticReply(text: String, ctx: FireContext, packageAllowed: (String) -> Boolean): ActionResult {
        val notification = ctx.event as? TriggerEvent.NotificationPosted
            ?: return ActionResult.Failure("reply_event_unverified")
        // whatsapp_reply solo su WhatsApp, notification_reply solo sulle altre app: ultima linea.
        if (!packageAllowed(notification.pkg)) return ActionResult.Failure("reply_package_untrusted")
        val delivery = replies.send(
            NotificationReplyRequest(
                packageName = notification.pkg,
                notificationKey = notification.notificationKey.orEmpty(),
                conversationId = notification.conversationId.orEmpty(),
                eventId = ctx.eventId,
                text = text,
            ),
        )
        return when (delivery) {
            NotificationReplyDelivery.Sent -> ActionResult.Success
            is NotificationReplyDelivery.Failed -> ActionResult.Failure(delivery.code)
        }
    }

    /** `notification_action` sulla notifica dell'evento realmente arrivato, mai su un'altra. */
    private fun notificationAction(action: Action.NotificationAction, ctx: FireContext): ActionResult {
        val notification = ctx.event as? TriggerEvent.NotificationPosted
            ?: return ActionResult.Failure(NotificationActionPolicy.CODE_EVENT_UNVERIFIED)
        val key = notification.notificationKey?.takeIf(String::isNotBlank)
            ?: return ActionResult.Failure(NotificationActionPolicy.CODE_EVENT_UNVERIFIED)
        val gateway = notificationActions
            ?: return ActionResult.Failure(NotificationActionPolicy.CODE_UNAVAILABLE)
        return gateway.perform(notification.pkg, key, action)
    }

    /**
     * Capture generativa RISOLTA: delega alla lane (single-consumer, budget via MeteredBrain, policy,
     * revalidazione) che chiama `brain.actResolved` framando il dato TAINTED fuori dal goal. Testo
     * concreto ⇒ `Success(capturedText)`; qualsiasi metaError (budget_exceeded, approval_changed,
     * act_timeout, …) ⇒ `Failure`, MAI un SUBMITTED-only che l'interprete degraderebbe a capture_missing.
     */
    private suspend fun executeProgramGenerative(
        action: Action.InvokeLlm,
        runtimeData: List<RuntimeDataBinding>,
        context: FireContext,
    ): ProgramActionResult {
        val result = generativeLane.submitAndAwait(context, action, runtimeData)
        val text = result.text
        return if (text != null) {
            ProgramActionResult(
                ActionResult.Success,
                capturedText = text.takeIf { action.captureAs != null },
            )
        } else {
            ProgramActionResult(ActionResult.Failure(result.metaError ?: "brain_failed"))
        }
    }

    private suspend inline fun success(block: () -> Unit): ActionResult {
        block()
        return ActionResult.Success
    }
}
