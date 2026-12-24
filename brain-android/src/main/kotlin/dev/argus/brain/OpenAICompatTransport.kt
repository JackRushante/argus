package dev.argus.brain

import dev.argus.engine.brain.ActResult
import dev.argus.engine.brain.CapabilityManifest
import dev.argus.engine.brain.CliBridgeParser
import dev.argus.engine.brain.CompileMetaError
import dev.argus.engine.brain.CompileResult
import dev.argus.engine.model.Action
import dev.argus.engine.model.GenerativeContract
import dev.argus.engine.model.LlmOutputPolicy
import dev.argus.engine.model.OutputSpec
import dev.argus.engine.model.StateContextClassification
import dev.argus.engine.runtime.DeviceState
import dev.argus.engine.runtime.FireContext
import dev.argus.engine.runtime.RuntimeDataBinding
import dev.argus.engine.runtime.TriggerEvent
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import dev.argus.engine.model.LocalNetworkPolicy
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.time.LocalDate
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Salute di un transport OpenAI-compat: metadati minimi, nessun segreto. */
data class OpenAiCompatHealth(override val model: String) : TransportHealth

/**
 * Transport per i provider che espongono l'API OpenAI Chat Completions
 * (OPENAI / GEMINI shim / OPENROUTER / CUSTOM_OPENAI_COMPAT). Un solo adapter, parametrizzato dal
 * [ProviderCatalog] via [ProviderSpec.quirks]: MAI `if (provider == ...)` nel corpo.
 *
 * `act`/`actV2` sono SINGLE-TURN come [CliBridgeTransport]: una sola chiamata al provider genera la
 * reply WhatsApp (nessun loop multi-turno computer-use, fuori scope P3). `compile` resta non
 * implementata fino a S6.
 *
 * Redazione: la chiave viaggia solo nell'header `Authorization`/`x-api-key`; non entra mai in
 * eccezioni, messaggi, `toString` o `TurnUsage`. I body remoti non vengono ripubblicati negli errori.
 *
 * Il consumo token di ogni turno viaggia dentro [ActResult.usage] (S12), non più in un campo laterale.
 */
class OpenAICompatTransport internal constructor(
    override val providerId: ProviderId,
    private val spec: ProviderSpec,
    private val config: ProviderConfig,
    private val apiKey: suspend () -> String?,
    private val client: OkHttpClient,
    private val allowCleartextForTests: Boolean,
    /** Giorno corrente per la riga di ricerca web di OpenRouter; iniettabile per i test. */
    private val clock: () -> LocalDate = { LocalDate.now() },
) : AgentTransport {

    constructor(
        providerId: ProviderId,
        spec: ProviderSpec,
        config: ProviderConfig,
        apiKey: suspend () -> String?,
        client: OkHttpClient = CliBridgeTransport.defaultClient(),
    ) : this(providerId, spec, config, apiKey, client, allowCleartextForTests = false)

    private val base = config.baseUrl.trimEnd('/').toHttpUrl()
    private val chatUrl = base.newBuilder()
        .addPathSegment(CHAT_SEGMENT)
        .addPathSegment(COMPLETIONS_SEGMENT)
        .build()

    /** Endpoint OpenAI Responses API (`{base}/responses`): usato solo dal path web [WebSearchMechanism.OPENAI_RESPONSES]. */
    private val responsesUrl = base.newBuilder()
        .addPathSegment(RESPONSES_SEGMENT)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        encodeDefaults = false
        explicitNulls = false
    }

    /** Riusa il parser sentinel dell'app (@@META@@ {json}): fail-soft, mai crash, stesso formato di Hermes. */
    private val compileParser = CliBridgeParser()

    /**
     * Primo livello dell'output strutturato che questo server non ha ancora rifiutato (indice di
     * [StructuredLevel]). Sale solo quando un livello più basso ha risposto dopo un rifiuto, così un
     * server che non conosce `response_format` costa un solo giro a vuoto, non uno per compile. Il
     * transport vive finché non cambia la configurazione del provider, quindi la memoria è per modello.
     */
    @Volatile
    private var structuredFloor: Int = 0

    init {
        require(base.username.isEmpty() && base.password.isEmpty()) { "baseUrl non deve contenere credenziali" }
        require(base.query == null && base.fragment == null) { "baseUrl non deve contenere query o fragment" }
        // Custom: http verso il telefono o la rete locale (#19), la stessa regola dello store. I test degli
        // altri provider usano un MockWebServer sul loopback.
        val allowedCleartext = base.scheme == "http" && (
            providerId == ProviderId.CUSTOM_OPENAI_COMPAT && LocalNetworkPolicy.allowsLlmCleartext(base.host) ||
                allowCleartextForTests && base.host in LOOPBACK_HTTP_HOSTS
            )
        require(base.isHttps || allowedCleartext) {
            "Il provider OpenAI-compat richiede HTTPS, o HTTP locale per Custom"
        }
    }

    /**
     * Compile client-side NL → [dev.argus.engine.model.AutomationDraft]. Riproduce il prompt di
     * Hermes (regole vincolanti + schema draft + contesto manifest/state), fa una POST
     * `chat/completions` senza tool e legge la risposta in uno di due modi.
     *
     * Output strutturato (0.5.1, `structuredOutput` del catalogo): la richiesta porta `response_format`
     * e il modello risponde con UN oggetto `{reply, draft, error_code}`. Un server che rifiuta il
     * parametro (400, 404, 405, 415, 422, 500) fa scendere di un livello (json_schema, json_object,
     * niente) senza spendere token; un modello che lo ignora e risponde col protocollo base si legge
     * comunque.
     *
     * Protocollo base: la riga finale `@@META@@ {json}` letta col parser sentinel dell'app, indipendente
     * dal tool-calling. Resta la base e il ripiego di tutto. Fail-soft: qualsiasi output non conforme
     * diventa un `metaError` tipizzato, mai un'eccezione oltre agli errori di trasporto/configurazione.
     */
    override suspend fun compile(
        message: String,
        manifest: CapabilityManifest,
        state: DeviceState,
    ): CompileResult {
        val cleanMessage = AgentMessageSupport.requireMessage(message)
        val token = resolveApiKey()
        val model = resolveModel()
        return compileAt(structuredStart(), NO_LATCH, cleanMessage, token, model, manifest, state)
    }

    /** Livello da cui parte il compile: quello del catalogo, alzato dai rifiuti già visti da questo server. */
    private fun structuredStart(): StructuredLevel =
        if (spec.quirks.structuredOutput == StructuredOutputMode.RESPONSE_FORMAT) {
            StructuredLevel.entries[structuredFloor.coerceIn(0, StructuredLevel.NONE.ordinal)]
        } else {
            StructuredLevel.NONE
        }

    /**
     * [latchTo]: il livello da ricordare se questa richiesta riesce, cioè quello sotto l'ultimo rifiuto
     * DUREVOLE ([StructuredOutput.isLastingRejection]); [NO_LATCH] se i rifiuti visti erano passeggeri.
     */
    private suspend fun compileAt(
        level: StructuredLevel,
        latchTo: Int,
        message: String,
        token: String?,
        model: String,
        manifest: CapabilityManifest,
        state: DeviceState,
    ): CompileResult {
        val messages = compileMessages(message, manifest, state, level)
        val request = ChatRequest(
            model = model,
            messages = messages,
            maxTokens = if (spec.quirks.outputCapParam == OutputCapParam.MAX_TOKENS) COMPILE_MAX_TOKENS else null,
            maxCompletionTokens = if (spec.quirks.outputCapParam == OutputCapParam.MAX_COMPLETION_TOKENS) COMPILE_MAX_TOKENS else null,
            reasoningEffort = config.reasoningEffort.wireValue,
            // Solo il compile (e solo dove il catalogo lo prevede): risposte più costanti. Act e health no.
            temperature = spec.quirks.compileTemperature,
            responseFormat = StructuredOutput.responseFormat(level),
        )
        val response = try {
            postChat(token, request, clientErrorsOnly = true)
        } catch (error: TransportException) {
            if (level == StructuredLevel.NONE || !StructuredOutput.isRejection(error)) throw error
            val next = level.next()
            val latch = if (StructuredOutput.isLastingRejection(error)) next.ordinal else latchTo
            return compileAt(next, latch, message, token, model, manifest, state)
        }
        // Un livello più basso ha risposto dopo un rifiuto che nomina il parametro: da ora questo server
        // parte da lì. Un 5xx passeggero o un 4xx su altro non lasciano memoria.
        if (latchTo != NO_LATCH) structuredFloor = maxOf(structuredFloor, latchTo)
        val usage = response.toTurnUsage(fallbackModel = model)
        val choice = response.choices.firstOrNull()
        val text = choice?.message?.content?.trim()
        // F5: la risposta grezza resta in memoria per le segnalazioni (mai nei log né nel DB).
        val rawText = CompileResult.capRaw(choice?.message?.content)
        val envelope = if (level != StructuredLevel.NONE && !text.isNullOrEmpty()) {
            compileParser.parseStructuredCompile(text)
        } else {
            null
        }
        val parsed = envelope ?: if (text.isNullOrEmpty()) {
            null
        } else {
            val raw = compileParser.parseCompile(text)
            // "nessun sentinel": il parser restituisce reply-only senza metaError; qui diventa un
            // codice tipizzato coerente col wire Hermes ("draft_missing"), così il chiamante
            // distingue sempre un draft assente da un successo.
            if (raw.draft == null && raw.metaError == null) raw.copy(metaError = "draft_missing") else raw
        }
        val viaEnvelope = envelope != null
        if (parsed?.draft != null) return parsed.copy(usage = usage, raw = rawText, structured = viaEnvelope)
        // B6: senza una bozza valida, distingui un output tagliato o istruzioni tagliate dal server
        // da un semplice "il modello non ha prodotto la regola".
        AgentMessageSupport.compileTruncationCode(
            outputLimitHit = choice?.finishReason == "length",
            reportedPromptTokens = response.usage?.promptTokens,
            promptChars = messages.sumOf { it.content.length },
        )?.let { code ->
            return CompileResult(parsed?.reply.orEmpty(), null, code, usage, raw = rawText, structured = viaEnvelope)
        }
        if (parsed == null) return CompileResult("", null, "empty_response", usage, structured = false)
        return parsed.copy(usage = usage, raw = rawText, structured = viaEnvelope)
    }

    private fun compileMessages(
        message: String,
        manifest: CapabilityManifest,
        state: DeviceState,
        level: StructuredLevel,
    ): List<ChatMessage> = listOf(
        ChatMessage(
            "system",
            AgentMessageSupport.compileSystemText(
                structuredRule = AgentMessageSupport.STRUCTURED_JSON_RULE.takeIf { level != StructuredLevel.NONE },
            ),
        ),
        ChatMessage("user", AgentMessageSupport.compileUserText(message, manifest, state)),
    )

    override suspend fun act(
        context: FireContext,
        goal: String,
        contextSources: List<String>,
        allowedTools: List<String>,
    ): ActResult {
        val cleanGoal = AgentMessageSupport.requireGoal(goal)
        val useReplyTool = AgentMessageSupport.requireGenerativeToolset(allowedTools)
        AgentMessageSupport.requireGenerativeContextSources(contextSources, useReplyTool)
        // Reply: esige una notifica WhatsApp 1:1 in arrivo. Sink NOTIFICA #59 (da timer/immediate):
        // nessuna notifica, il testo nasce dal solo goal (+ web/state).
        val notification =
            if (useReplyTool) AgentMessageSupport.requireReplyNotification(context) else null
        val stateLines = if ("state" in contextSources) AgentMessageSupport.safeStateLines(context.state) else emptyList()
        val webRequested = GenerativeContract.TOOL_WEB_SEARCH in allowedTools
        return generate(
            goal = cleanGoal,
            notification = notification,
            stateLines = stateLines,
            webRequested = webRequested,
            useReplyTool = useReplyTool,
        )
    }

    override suspend fun actResolved(
        context: FireContext,
        goal: String,
        contextSources: List<String>,
        allowedTools: List<String>,
        runtimeData: List<RuntimeDataBinding>,
    ): ActResult {
        // Stessa validazione di act(): il goal risolto porta solo i marker opachi. Il dato runtime
        // TAINTED viaggia in un messaggio DATA separato (mai nel system) via [runtimeData].
        val cleanGoal = AgentMessageSupport.requireGoal(goal)
        val useReplyTool = AgentMessageSupport.requireGenerativeToolset(allowedTools)
        AgentMessageSupport.requireGenerativeContextSources(contextSources, useReplyTool)
        val notification =
            if (useReplyTool) AgentMessageSupport.requireReplyNotification(context) else null
        val stateLines = if ("state" in contextSources) AgentMessageSupport.safeStateLines(context.state) else emptyList()
        val webRequested = GenerativeContract.TOOL_WEB_SEARCH in allowedTools
        return generate(
            goal = cleanGoal,
            notification = notification,
            stateLines = stateLines,
            webRequested = webRequested,
            useReplyTool = useReplyTool,
            runtimeData = runtimeData,
        )
    }

    /**
     * 0.8 `invoke_llm.output`: il goal porta l'istruzione fissa della forma e, dove il catalogo prevede
     * `response_format`, la richiesta chiede `{"answer": …}` con enum, intero limitato o booleano. Un server
     * che rifiuta lo schema fa ripartire la richiesta senza `response_format`. La lane ricontrolla sempre
     * il testo: questa è solo una richiesta al modello.
     */
    override suspend fun actConstrained(
        context: FireContext,
        goal: String,
        contextSources: List<String>,
        allowedTools: List<String>,
        runtimeData: List<RuntimeDataBinding>,
        output: OutputSpec,
    ): ActResult {
        val cleanGoal = AgentMessageSupport.requireGoal(LlmOutputPolicy.constrainedGoal(goal, output))
        val useReplyTool = AgentMessageSupport.requireGenerativeToolset(allowedTools)
        if (useReplyTool) throw config("una risposta vincolata non è una reply")
        AgentMessageSupport.requireGenerativeContextSources(contextSources, useReplyTool)
        val stateLines = if ("state" in contextSources) AgentMessageSupport.safeStateLines(context.state) else emptyList()
        val webRequested = GenerativeContract.TOOL_WEB_SEARCH in allowedTools
        if (structuredStart() == StructuredLevel.SCHEMA) {
            try {
                val structured = generate(
                    goal = cleanGoal,
                    notification = null,
                    stateLines = stateLines,
                    webRequested = webRequested,
                    useReplyTool = false,
                    runtimeData = runtimeData,
                    responseFormat = StructuredOutput.answerFormat(output),
                )
                val text = structured.text ?: return structured
                return structured.copy(text = StructuredOutput.unwrapAnswer(text))
            } catch (error: TransportException) {
                if (!StructuredOutput.isRejection(error)) throw error
            }
        }
        return generate(
            goal = cleanGoal,
            notification = null,
            stateLines = stateLines,
            webRequested = webRequested,
            useReplyTool = false,
            runtimeData = runtimeData,
        )
    }

    override suspend fun actV2(context: FireContext, action: Action.InvokeLlmV2): ActResult {
        val cleanGoal = AgentMessageSupport.requireGoal(action.goal)
        if (!GenerativeContract.isAllowedToolset(action.allowedTools) || !action.replyTargetSender) {
            throw config("contratto act v2 non supportato")
        }
        if (action.timeoutMs !in AgentMessageSupport.MIN_ACT_TIMEOUT_MILLIS..AgentMessageSupport.MAX_ACT_TIMEOUT_MILLIS) {
            throw config("timeout act v2 non valido")
        }
        if (action.stateContext.isEmpty() ||
            action.stateContext.size > StateContextClassification.MAX_QUERIES ||
            action.stateContext.map { it.query.canonicalId }.distinct().size != action.stateContext.size
        ) {
            throw config("state context act v2 non valido")
        }
        val notification = AgentMessageSupport.requireReplyNotification(context)
        val stateLines = action.stateContext.map { approved -> AgentMessageSupport.toStateLine(approved, context.state) }
        val webRequested = GenerativeContract.TOOL_WEB_SEARCH in action.allowedTools
        // act v2 è sempre un reply (allowedTools include whatsapp_reply): reply tool sempre attivo.
        return generate(
            goal = cleanGoal,
            notification = notification,
            stateLines = stateLines,
            webRequested = webRequested,
            useReplyTool = true,
        )
    }

    override suspend fun health(): TransportHealth {
        val token = resolveApiKey()
        val model = resolveModel()
        val cap = spec.quirks.healthMaxTokens
        val response = try {
            ping(token, model, cap)
        } catch (error: TransportException) {
            // Anche un modello di OpenRouter o di un server Custom può rifiutare un tetto troppo basso: la chiave
            // e il modello vanno bene, quindi si riprova una volta sola con lo spazio per il ragionamento.
            if (cap >= HEALTH_REASONING_MAX_TOKENS || !error.isOutputCapTooLow()) throw error
            ping(token, model, HEALTH_REASONING_MAX_TOKENS)
        }
        return OpenAiCompatHealth(model = response.model?.takeIf { it.isNotBlank() } ?: model)
    }

    private suspend fun ping(token: String?, model: String, cap: Int): ChatResponse {
        val request = ChatRequest(
            model = model,
            messages = listOf(ChatMessage("user", HEALTH_PING)),
            maxTokens = if (spec.quirks.outputCapParam == OutputCapParam.MAX_TOKENS) cap else null,
            maxCompletionTokens = if (spec.quirks.outputCapParam == OutputCapParam.MAX_COMPLETION_TOKENS) cap else null,
            reasoningEffort = config.reasoningEffort.wireValue,
        )
        // Il test di connessione porta il messaggio del provider su ogni errore (chiave configurata mascherata).
        return postChat(token, request, clientErrorsOnly = false)
    }

    private fun TransportException.isOutputCapTooLow(): Boolean =
        statusCode == 400 && OUTPUT_CAP_TOO_LOW.containsMatchIn(providerMessage.orEmpty())

    /**
     * User message del turno: framing "Messaggio ricevuto…" quando c'è una notifica (reply); obiettivo
     * (+ state lines) del sink NOTIFICA #59 (nessuna notifica) quando [notification] è null.
     */
    private fun userMessageFor(
        goal: String,
        notification: TriggerEvent.NotificationPosted?,
        stateLines: List<String>,
    ): String =
        if (notification != null) AgentMessageSupport.actUserText(notification, stateLines)
        else AgentMessageSupport.actUserTextNotification(goal, stateLines)

    /**
     * Riga di ricerca web di OpenRouter: la data, i fatti correnti e la risposta in testo semplice, senza
     * link né citazioni. Col plugin `web` stava nel suo `search_prompt`; il server tool non lo ha, quindi
     * va nel system.
     */
    private fun openRouterSearchPrompt(): String =
        "Today is ${clock()}. Use web search for current facts. " +
            "Answer in plain text: no links, no markdown, no citations."

    private suspend fun generate(
        goal: String,
        notification: TriggerEvent.NotificationPosted?,
        stateLines: List<String>,
        webRequested: Boolean,
        useReplyTool: Boolean,
        runtimeData: List<RuntimeDataBinding> = emptyList(),
        /** 0.8: solo la risposta vincolata, solo su Chat Completions (i percorsi web la ignorano). */
        responseFormat: JsonObject? = null,
    ): ActResult {
        val token = resolveApiKey()
        val baseModel = resolveModel()
        // Web search server-side, single-turn: applica il meccanismo del provider SOLO se il web è
        // richiesto E supportato. Se richiesto ma NONE → degradazione graziosa (genera normalmente).
        val applyWeb = webRequested && spec.quirks.webSearch != WebSearchMechanism.NONE
        // OpenAI e Gemini fanno web con endpoint/codec DIVERSI da Chat Completions: il provider esegue il
        // loop web internamente e genera il testo direttamente (nessun reply tool, system PLAIN). Deviamo
        // prima di costruire la ChatRequest, a prescindere da useReplyTool (vale anche per il sink notifica).
        if (applyWeb) {
            when (spec.quirks.webSearch) {
                WebSearchMechanism.OPENAI_RESPONSES ->
                    return generateViaResponses(
                        goal, notification, stateLines, requireNotNull(token), baseModel, runtimeData,
                    )
                WebSearchMechanism.GEMINI_NATIVE ->
                    return generateViaGeminiNative(
                        goal, notification, stateLines, requireNotNull(token), baseModel, runtimeData,
                    )
                else -> Unit // OPENROUTER_SERVER_TOOL resta su Chat Completions (server tool nei `tools`).
            }
        }
        // OpenRouter attiva il loop web con il server tool `{"type":"openrouter:web_search"}` accanto agli
        // altri `tools` e lascia `model` intatto (anche per i preset `@preset/...`: il suffisso `:online`
        // li rompe con un 404). Il plugin `web` e il suffisso sono deprecati. Il server tool non ha un
        // `search_prompt`: la data e la forma della risposta (testo semplice, senza link né citazioni)
        // stanno nel system. `max_tool_calls` limita le ricerche, ognuna a pagamento. Gli altri provider
        // non inviano nulla di tutto ciò.
        val openRouterWeb = applyWeb && spec.quirks.webSearch == WebSearchMechanism.OPENROUTER_SERVER_TOOL
        val tools = buildList<JsonObject> {
            if (useReplyTool) add(replyToolDef())
            if (openRouterWeb) add(OPENROUTER_WEB_SEARCH_TOOL)
        }
        // Sink NOTIFICA #59 (useReplyTool=false): NIENTE reply tool, NESSUN tool_choice, system della
        // NOTIFICA (nessun framing WhatsApp). Il modello (con o senza web OpenRouter) produce testo
        // semplice preso dal `content`. Reply (useReplyTool=true): invariato (reply tool + actSystemText).
        val systemText = if (useReplyTool) {
            AgentMessageSupport.actSystemText(goal)
        } else {
            AgentMessageSupport.actSystemTextNotification(goal, webAllowed = applyWeb)
        }
        val request = ChatRequest(
            model = baseModel,
            messages = buildList {
                add(ChatMessage("system", if (openRouterWeb) "$systemText ${openRouterSearchPrompt()}" else systemText))
                add(ChatMessage("user", userMessageFor(goal, notification, stateLines)))
                // Dato runtime TAINTED: messaggio DATA separato, MAI concatenato al system.
                AgentMessageSupport.actRuntimeDataText(runtimeData)?.let { add(ChatMessage("user", it)) }
            },
            tools = tools.takeIf { it.isNotEmpty() },
            // Con il web attivo il reply NON va forzato: forzarlo impedirebbe la ricerca. `replyText()`
            // fa `fromTool ?: content`, quindi il testo finale post-web (content) arriva comunque.
            toolChoice = when {
                !useReplyTool -> null
                applyWeb || spec.quirks.forceToolChoiceAuto -> JsonPrimitive("auto")
                else -> FORCED_REPLY_CHOICE
            },
            maxTokens = if (spec.quirks.outputCapParam == OutputCapParam.MAX_TOKENS) MAX_OUTPUT_TOKENS else null,
            maxCompletionTokens = if (spec.quirks.outputCapParam == OutputCapParam.MAX_COMPLETION_TOKENS) MAX_OUTPUT_TOKENS else null,
            reasoningEffort = actReasoningEffort(baseModel, hasTools = tools.isNotEmpty()),
            maxToolCalls = OPENROUTER_MAX_TOOL_CALLS.takeIf { openRouterWeb },
            responseFormat = responseFormat,
        )
        val response = postChat(token, request, clientErrorsOnly = true)
        val usage = response.toTurnUsage(fallbackModel = baseModel)
        return when (val reply = response.replyText(useReplyTool)) {
            is AgentMessageSupport.ReplyExtraction.Text ->
                ActResult(text = reply.value, metaError = null, usage = usage)
            AgentMessageSupport.ReplyExtraction.ToolMissing ->
                ActResult(text = null, metaError = REPLY_TOOL_MISSING, usage = usage)
            AgentMessageSupport.ReplyExtraction.Empty ->
                ActResult(text = null, metaError = "empty_response", usage = usage)
            AgentMessageSupport.ReplyExtraction.Truncated ->
                ActResult(text = null, metaError = CompileMetaError.OUTPUT_TRUNCATED, usage = usage)
        }
    }

    /**
     * OpenAI accetta le funzioni su Chat Completions solo con `reasoning_effort: "none"`, e da GPT-5.1 in poi
     * il valore di serie è un altro: senza il campo la risposta col reply tool è un 400. I modelli più vecchi
     * (`gpt-5`, `gpt-5-mini`) non conoscono `none` e restano senza il campo.
     */
    private fun actReasoningEffort(model: String, hasTools: Boolean): String? =
        if (hasTools && providerId == ProviderId.OPENAI && OPENAI_NONE_EFFORT.containsMatchIn(model)) {
            ReasoningEffort.NONE.wireValue
        } else {
            config.reasoningEffort.wireValue
        }

    /** Esito dei percorsi web in testo semplice (Responses, Gemini nativo): mai un testo tagliato. */
    private fun plainActResult(extraction: AgentMessageSupport.ReplyExtraction, usage: TurnUsage?): ActResult =
        when (extraction) {
            is AgentMessageSupport.ReplyExtraction.Text -> ActResult(text = extraction.value, metaError = null, usage = usage)
            AgentMessageSupport.ReplyExtraction.Truncated ->
                ActResult(text = null, metaError = CompileMetaError.OUTPUT_TRUNCATED, usage = usage)
            else -> ActResult(text = null, metaError = "empty_response", usage = usage)
        }

    /**
     * Web OpenAI via Responses API (`POST {base}/responses`, es. `https://api.openai.com/v1/responses`),
     * auth Bearer come Chat Completions. Body: `{"model","input":[{role,content}...],"tools":[{"type":
     * "web_search"}]}` — nessun reply tool, il modello genera il testo direttamente. La risposta ha
     * `output` come array di item eterogenei: prendiamo l'item `type=message` e concateniamo i suoi
     * `content[].text` con `type=output_text` (gli altri, es. `web_search_call`, si ignorano). Usage da
     * `usage.input_tokens`/`usage.output_tokens`. Single-turn: il loop web è interno lato OpenAI.
     */
    private suspend fun generateViaResponses(
        goal: String,
        notification: TriggerEvent.NotificationPosted?,
        stateLines: List<String>,
        token: String,
        baseModel: String,
        runtimeData: List<RuntimeDataBinding> = emptyList(),
    ): ActResult {
        // Reply (notification presente) → system PLAIN con framing WhatsApp. Sink NOTIFICA #59
        // (notification null) → system della NOTIFICA, senza alcun riferimento a un messaggio ricevuto.
        val request = ResponsesRequest(
            model = baseModel,
            input = buildList {
                add(
                    ResponsesInputMessage(
                        "system",
                        if (notification != null) AgentMessageSupport.actSystemTextPlain(goal)
                        else AgentMessageSupport.actSystemTextNotification(goal, webAllowed = true),
                    ),
                )
                add(ResponsesInputMessage("user", userMessageFor(goal, notification, stateLines)))
                // Dato runtime TAINTED: input DATA separato, MAI nel system.
                AgentMessageSupport.actRuntimeDataText(runtimeData)?.let { add(ResponsesInputMessage("user", it)) }
            },
            tools = listOf(WEB_SEARCH_TOOL),
            // S6: tetti espliciti sul percorso web (il loop di ricerca è interno e a pagamento) e
            // nessuna conservazione lato OpenAI della conversazione.
            maxOutputTokens = RESPONSES_MAX_OUTPUT_TOKENS,
            maxToolCalls = RESPONSES_MAX_TOOL_CALLS,
            store = false,
        )
        val payload = json.encodeToString(request)
        val httpRequest = buildBearerRequest(responsesUrl, token, payload)
        val response = parseJson(
            execute(httpRequest, ErrorDiagnostics(listOf(token), clientErrorsOnly = true)),
            ResponsesResponse.serializer(),
        )
        val usage = response.toTurnUsage(fallbackModel = baseModel)
        return plainActResult(response.replyText(), usage)
    }

    /**
     * Web Gemini via API nativa `generateContent` (`POST {geminiHost}/v1beta/models/{model}:
     * generateContent`, header `x-goog-api-key`), derivata dal baseUrl compat togliendo `/openai`. Body:
     * `{"contents":[{"role":"user","parts":[{text}]}],"systemInstruction":{"parts":[{text}]},"tools":
     * [{"google_search":{}}]}` — nessun reply tool, il modello genera il testo direttamente. La risposta
     * ha il testo in `candidates[0].content.parts[].text` (concatenati); usage da
     * `usageMetadata.promptTokenCount`/`candidatesTokenCount`. Single-turn: il grounding è interno lato Google.
     */
    private suspend fun generateViaGeminiNative(
        goal: String,
        notification: TriggerEvent.NotificationPosted?,
        stateLines: List<String>,
        token: String,
        baseModel: String,
        runtimeData: List<RuntimeDataBinding> = emptyList(),
    ): ActResult {
        // Reply (notification presente) → system PLAIN con framing WhatsApp. Sink NOTIFICA #59
        // (notification null) → system della NOTIFICA, senza riferimenti a un messaggio ricevuto.
        val request = GeminiNativeRequest(
            contents = buildList {
                add(
                    GeminiContent(
                        role = "user",
                        parts = listOf(GeminiPart(userMessageFor(goal, notification, stateLines))),
                    ),
                )
                // Dato runtime TAINTED: content DATA separato, MAI nella systemInstruction.
                AgentMessageSupport.actRuntimeDataText(runtimeData)?.let {
                    add(GeminiContent(role = "user", parts = listOf(GeminiPart(it))))
                }
            },
            systemInstruction = GeminiSystemInstruction(
                parts = listOf(
                    GeminiPart(
                        if (notification != null) AgentMessageSupport.actSystemTextPlain(goal)
                        else AgentMessageSupport.actSystemTextNotification(goal, webAllowed = true),
                    ),
                ),
            ),
            tools = listOf(GOOGLE_SEARCH_TOOL),
            // S6: tetto di output e di "pensiero" espliciti sul percorso web nativo.
            generationConfig = GeminiGenerationConfig(
                maxOutputTokens = GEMINI_MAX_OUTPUT_TOKENS,
                thinkingConfig = GeminiThinkingConfig(thinkingBudget = GEMINI_THINKING_BUDGET),
            ),
        )
        val payload = json.encodeToString(request)
        val httpRequest = buildGoogleApiKeyRequest(geminiNativeUrl(baseModel), token, payload)
        val response = parseJson(
            execute(httpRequest, ErrorDiagnostics(listOf(token), clientErrorsOnly = true)),
            GeminiNativeResponse.serializer(),
        )
        val usage = response.toTurnUsage(fallbackModel = baseModel)
        return plainActResult(response.replyText(), usage)
    }

    /**
     * URL nativo Gemini: parte dal baseUrl compat (`.../v1beta/openai`), toglie l'ultimo segmento
     * `openai` per arrivare a `.../v1beta`, poi aggiunge `models/{model}:generateContent`. Il `:` resta
     * letterale nel segmento di path (pchar valido, okhttp non lo percent-encoda).
     */
    private fun geminiNativeUrl(model: String): HttpUrl {
        val builder = base.newBuilder()
        val segments = base.pathSegments
        if (segments.isNotEmpty() && segments.last() == OPENAI_COMPAT_SEGMENT) {
            builder.removePathSegment(segments.size - 1)
        }
        return builder
            .addPathSegment(MODELS_SEGMENT)
            .addPathSegment("$model:$GENERATE_CONTENT_ACTION")
            .build()
    }

    /**
     * POST su Chat Completions (compile, act, health). Con effort `none`, un 400 che parla di
     * ragionamento obbligatorio (Gemini Flash, GLM Flash e MiniMax Flash su OpenRouter: «Reasoning is
     * mandatory for this endpoint and cannot be disabled») si ripete UNA volta, identico, con effort
     * `low`. Ogni altro errore, e ogni altro effort, passa senza ritentativi.
     */
    private suspend fun postChat(token: String?, request: ChatRequest, clientErrorsOnly: Boolean): ChatResponse {
        val retryable = request.reasoningEffort == ReasoningEffort.NONE.wireValue
        val firstTry = ErrorDiagnostics(listOf(token), clientErrorsOnly, detectMandatoryReasoning = retryable)
        val body = try {
            execute(buildRequest(token, json.encodeToString(request)), firstTry)
        } catch (_: MandatoryReasoningRejected) {
            val low = request.copy(reasoningEffort = ReasoningEffort.LOW.wireValue)
            execute(buildRequest(token, json.encodeToString(low)), ErrorDiagnostics(listOf(token), clientErrorsOnly))
        }
        return parseChatResponse(body, listOf(token))
    }

    private fun buildRequest(token: String?, payload: String): Request {
        val builder = Request.Builder()
            .url(chatUrl)
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA))
        if (token != null) {
            when (spec.authStyle) {
                AuthStyle.BEARER -> builder.header("Authorization", "Bearer $token")
                AuthStyle.X_API_KEY -> builder.header("x-api-key", token)
            }
        }
        spec.quirks.extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    /** POST con auth Bearer verso [url] (Responses API): la chiave viaggia solo nell'header, mai altrove. */
    private fun buildBearerRequest(url: HttpUrl, token: String, payload: String): Request =
        Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $token")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()

    /** POST con auth `x-goog-api-key` verso [url] (Gemini nativo): NON Bearer, la chiave solo nell'header. */
    private fun buildGoogleApiKeyRequest(url: HttpUrl, token: String, payload: String): Request =
        Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header(GOOG_API_KEY_HEADER, token)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()

    private suspend fun resolveApiKey(): String? {
        val stored = apiKey()
        if (stored != null) return AgentMessageSupport.requireKey(stored)
        if (spec.apiKeyRequired) return AgentMessageSupport.requireKey(null)
        return null
    }

    private fun resolveModel(): String =
        config.model?.trim()?.takeIf { it.isNotEmpty() }
            ?: spec.defaultModels.firstOrNull()
            ?: throw config("modello non configurato")

    private fun replyToolDef(): JsonObject = buildJsonObject {
        put("type", "function")
        putJsonObject("function") {
            put("name", AgentMessageSupport.REPLY_TOOL)
            put("description", "Invia la risposta WhatsApp all'utente. Fornisci solo il testo.")
            putJsonObject("parameters") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("text") {
                        put("type", "string")
                        put("description", "Il testo della risposta da inviare.")
                    }
                }
                putJsonArray("required") { add(JsonPrimitive("text")) }
                put("additionalProperties", false)
            }
        }
    }

    private fun ChatResponse.replyText(useReplyTool: Boolean): AgentMessageSupport.ReplyExtraction {
        val choice = choices.firstOrNull() ?: return AgentMessageSupport.ReplyExtraction.Empty
        val message = choice.message ?: return AgentMessageSupport.ReplyExtraction.Empty
        val fromTool = message.toolCalls
            ?.firstOrNull { it.function?.name == AgentMessageSupport.REPLY_TOOL }
            ?.function?.arguments
            ?.let { args ->
                runCatching { json.parseToJsonElement(args).jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    .getOrNull()
            }
        return AgentMessageSupport.extractReply(
            toolText = fromTool,
            content = message.content,
            useReplyTool = useReplyTool,
            finishedNormally = choice.finishReason == "stop",
            truncated = choice.finishReason != null && choice.finishReason != "stop",
        )
    }

    private fun ChatResponse.toTurnUsage(fallbackModel: String): TurnUsage? {
        val u = usage ?: return null
        val input = u.promptTokens ?: return null
        val output = u.completionTokens ?: return null
        if (input < 0 || output < 0) return null
        // Un campo facoltativo anomalo si scarta da solo: il turno resta contato (input e output).
        return TurnUsages.build(
            inputTokens = input,
            outputTokens = output,
            model = model,
            fallbackModel = fallbackModel,
            cachedInputTokens = u.promptTokensDetails?.cachedTokens?.takeIf { it >= 0 },
            reasoningTokens = u.completionTokensDetails?.reasoningTokens?.takeIf { it >= 0 },
            finishReason = choices.firstOrNull()?.finishReason,
            webSearches = (u.serverToolUseDetails ?: u.serverToolUse)?.webSearchRequests
                ?.takeIf { it in 1..TurnUsage.MAX_WEB_SEARCHES }
                ?.toInt(),
        )
    }

    /**
     * OpenRouter può rispondere 200 con il solo `error` (il fornitore è fallito dopo le intestazioni): vale
     * come l'errore HTTP del suo `code`, non come una risposta vuota.
     */
    private fun parseChatResponse(body: String, secrets: List<String?> = emptyList()): ChatResponse {
        val response = parseJson(body, ChatResponse.serializer())
        val error = response.error as? JsonObject
        if (error == null || response.choices.isNotEmpty()) return response
        val status = (error["code"] as? JsonPrimitive)?.intOrNull
        throw TransportException(
            status?.let { kindFor(it, body) } ?: TransportErrorKind.PROTOCOL,
            "Provider error in a successful response",
            statusCode = status,
            providerMessage = ProviderErrorMessage.extract(body, secrets),
        )
    }

    /** Un 403 di moderazione non è una chiave rifiutata: resta un errore HTTP 403, con il suo testo. */
    private fun kindFor(status: Int, errorBody: String?): TransportErrorKind = when {
        status == 403 && errorBody?.contains(MODERATION_MARK) == true -> TransportErrorKind.HTTP
        status == 401 || status == 403 -> TransportErrorKind.AUTH
        status == 402 -> TransportErrorKind.BUDGET
        status == 429 -> TransportErrorKind.RATE_LIMIT
        else -> TransportErrorKind.HTTP
    }

    /** Deserializza in [T] mappando ogni fallita in un errore PROTOCOL tipizzato, senza ripubblicare il body. */
    private fun <T> parseJson(body: String, deserializer: DeserializationStrategy<T>): T =
        try {
            json.decodeFromString(deserializer, body)
        } catch (error: SerializationException) {
            throw TransportException(TransportErrorKind.PROTOCOL, "risposta provider non valida", cause = error)
        } catch (error: IllegalArgumentException) {
            throw TransportException(TransportErrorKind.PROTOCOL, "risposta provider non valida", cause = error)
        }

    /**
     * Testo Responses: item `type=message` → `content[]` `type=output_text` concatenati (il resto si ignora).
     * B5: `status` diverso da `completed` (es. `incomplete` per `max_output_tokens`) o un
     * `incomplete_details` presente = testo tagliato, mai spedito né notificato.
     */
    private fun ResponsesResponse.replyText(): AgentMessageSupport.ReplyExtraction {
        val raw = output.asSequence()
            .filter { it.type == "message" }
            .flatMap { (it.content ?: emptyList()).asSequence() }
            .filter { it.type == "output_text" }
            .mapNotNull { it.text }
            .joinToString(separator = "")
            .takeIf { it.isNotEmpty() }
        val truncated = status != null && status != RESPONSES_COMPLETED || incompleteDetails != null
        return plainReply(raw, truncated)
    }

    private fun ResponsesResponse.toTurnUsage(fallbackModel: String): TurnUsage? {
        val u = usage ?: return null
        val input = u.inputTokens ?: return null
        val output = u.outputTokens ?: return null
        if (input < 0 || output < 0) return null
        return TurnUsages.build(
            inputTokens = input,
            outputTokens = output,
            model = model,
            fallbackModel = fallbackModel,
            webSearches = this.output.count { it.type == "web_search_call" }.takeIf { it > 0 },
        )
    }

    /**
     * Testo Gemini nativo: `candidates[0].content.parts[].text` concatenati. B5: un `finishReason` diverso
     * da `STOP` (`MAX_TOKENS`, `SAFETY`, `RECITATION`…) = testo tagliato.
     */
    private fun GeminiNativeResponse.replyText(): AgentMessageSupport.ReplyExtraction {
        val candidate = candidates.firstOrNull()
        val raw = candidate?.content?.parts.orEmpty()
            .asSequence()
            .mapNotNull { it.text }
            .joinToString(separator = "")
            .takeIf { it.isNotEmpty() }
        val reason = candidate?.finishReason
        return plainReply(raw, truncated = reason != null && reason != GEMINI_STOP)
    }

    /** Testo dei percorsi senza reply tool: senza `<think>`, mai un ragionamento rimasto aperto né un testo tagliato. */
    private fun plainReply(raw: String?, truncated: Boolean): AgentMessageSupport.ReplyExtraction =
        AgentMessageSupport.extractReply(null, raw, useReplyTool = false, finishedNormally = !truncated, truncated = truncated)

    private fun GeminiNativeResponse.toTurnUsage(fallbackModel: String): TurnUsage? {
        val u = usageMetadata ?: return null
        val input = u.promptTokenCount ?: return null
        val candidates = u.candidatesTokenCount ?: return null
        if (input < 0 || candidates < 0) return null
        // I token di "pensiero" sono FATTURATI come output ma `candidatesTokenCount` non li include:
        // sommarli qui tiene allineati costo stimato e token contati.
        val thoughts = u.thoughtsTokenCount?.takeIf { it in 1..TurnUsage.MAX_TOKENS_PER_TURN } ?: 0L
        return TurnUsages.build(
            inputTokens = input,
            outputTokens = candidates + thoughts,
            model = modelVersion,
            fallbackModel = fallbackModel,
            reasoningTokens = thoughts.takeIf { it > 0 },
        )
    }

    /**
     * Esegue la chiamata. Con [diagnostics] un errore HTTP porta anche il messaggio ripulito del provider
     * in [TransportException.providerMessage] (su ogni errore per `health()`, sui soli 4xx per compile e
     * act); senza, il body d'errore non si legge.
     */
    private suspend fun execute(request: Request, diagnostics: ErrorDiagnostics? = null): String {
        val call = client.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    val kind = if (error is InterruptedIOException) {
                        TransportErrorKind.TIMEOUT
                    } else {
                        TransportErrorKind.NETWORK
                    }
                    continuation.resumeWithException(
                        TransportException(kind, "chiamata provider fallita", cause = error),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching { response.use { readSuccessfulJson(it, diagnostics) } }
                    result.fold(
                        onSuccess = { continuation.resume(it) },
                        onFailure = { error ->
                            val mapped = when (error) {
                                is TransportException -> error
                                is InterruptedIOException -> TransportException(
                                    TransportErrorKind.TIMEOUT, "lettura provider in timeout", cause = error,
                                )
                                is IOException -> TransportException(
                                    TransportErrorKind.NETWORK, "lettura provider fallita", cause = error,
                                )
                                else -> TransportException(
                                    TransportErrorKind.PROTOCOL, "risposta provider non valida", cause = error,
                                )
                            }
                            continuation.resumeWithException(mapped)
                        },
                    )
                }
            })
        }
    }

    private fun readSuccessfulJson(response: Response, diagnostics: ErrorDiagnostics?): String {
        if (!response.isSuccessful) {
            val messageRequest = diagnostics?.takeIf { it.covers(response.code) }
            val probesReasoning = diagnostics?.detectMandatoryReasoning == true && response.code == 400
            val errorBody = if (messageRequest != null || probesReasoning) {
                runCatching { response.peekBody(MAX_ERROR_BODY_BYTES).string() }.getOrNull()
            } else {
                null
            }
            val providerMessage = messageRequest?.let { ProviderErrorMessage.extract(errorBody, it.secrets) }
            if (probesReasoning && errorBody != null && MANDATORY_REASONING.containsMatchIn(errorBody)) {
                throw MandatoryReasoningRejected(providerMessage)
            }
            throw TransportException(
                kindFor(response.code, errorBody),
                "Provider HTTP ${response.code}",
                statusCode = response.code,
                providerMessage = providerMessage,
            )
        }
        val body = response.body
            ?: throw TransportException(TransportErrorKind.PROTOCOL, "risposta senza body")
        val mediaType = body.contentType()
        if (mediaType == null || mediaType.type != "application" ||
            mediaType.subtype != "json" && !mediaType.subtype.endsWith("+json")
        ) {
            throw TransportException(TransportErrorKind.PROTOCOL, "content-type non JSON")
        }
        if (body.contentLength() > MAX_RESPONSE_BYTES) {
            throw TransportException(TransportErrorKind.PROTOCOL, "risposta troppo grande")
        }
        val source = body.source()
        if (source.request(MAX_RESPONSE_BYTES + 1L)) {
            throw TransportException(TransportErrorKind.PROTOCOL, "risposta troppo grande")
        }
        return source.readUtf8()
    }

    private fun config(message: String) = TransportException(TransportErrorKind.CONFIGURATION, message)

    /**
     * Richiesta di diagnostica dell'errore HTTP: [secrets] sono i valori da mascherare nel messaggio.
     * Con [clientErrorsOnly] (compile e act) il messaggio si legge solo sui 4xx: un 5xx è spesso una
     * pagina del gateway, non un testo utile; il test di connessione lo legge su ogni errore.
     * Con [detectMandatoryReasoning] un 400 che parla di ragionamento diventa [MandatoryReasoningRejected].
     */
    private class ErrorDiagnostics(
        val secrets: List<String?>,
        val clientErrorsOnly: Boolean = false,
        val detectMandatoryReasoning: Boolean = false,
    ) {
        fun covers(status: Int): Boolean = !clientErrorsOnly || status in 400..499
    }

    /** 400 «il ragionamento è obbligatorio»: è un [TransportException] HTTP 400 a tutti gli effetti, [postChat] lo ritenta. */
    private class MandatoryReasoningRejected(providerMessage: String?) : TransportException(
        TransportErrorKind.HTTP,
        "Provider HTTP 400",
        statusCode = 400,
        providerMessage = providerMessage,
    )

    @Serializable
    private data class ChatRequest(
        val model: String,
        val messages: List<ChatMessage>,
        val tools: List<JsonObject>? = null,
        @SerialName("tool_choice") val toolChoice: JsonElement? = null,
        @SerialName("max_tokens") val maxTokens: Int? = null,
        @SerialName("max_completion_tokens") val maxCompletionTokens: Int? = null,
        @SerialName("reasoning_effort") val reasoningEffort: String? = null,
        val temperature: Double? = null,
        /** Solo il compile con output strutturato (0.5.1): `json_schema` o `json_object`. Assente (null) altrove. */
        @SerialName("response_format") val responseFormat: JsonObject? = null,
        /** Solo OpenRouter con web richiesto: tetto ai passi dei server tool (ogni ricerca è a pagamento). */
        @SerialName("max_tool_calls") val maxToolCalls: Int? = null,
    )

    @Serializable
    private data class ChatMessage(val role: String, val content: String)

    // --- Responses API (OpenAI web, #57) ---

    @Serializable
    private data class ResponsesRequest(
        val model: String,
        val input: List<ResponsesInputMessage>,
        val tools: List<JsonObject>,
        @SerialName("max_output_tokens") val maxOutputTokens: Int,
        @SerialName("max_tool_calls") val maxToolCalls: Int,
        val store: Boolean,
    )

    @Serializable
    private data class ResponsesInputMessage(val role: String, val content: String)

    @Serializable
    private data class ResponsesResponse(
        val output: List<ResponsesOutputItem> = emptyList(),
        val usage: ResponsesUsage? = null,
        val model: String? = null,
        /** `completed`, `incomplete`, `failed`, … (B5). */
        val status: String? = null,
        @SerialName("incomplete_details") val incompleteDetails: JsonObject? = null,
    )

    @Serializable
    private data class ResponsesOutputItem(
        val type: String? = null,
        val content: List<ResponsesContentPart>? = null,
    )

    @Serializable
    private data class ResponsesContentPart(
        val type: String? = null,
        val text: String? = null,
    )

    @Serializable
    private data class ResponsesUsage(
        @SerialName("input_tokens") val inputTokens: Long? = null,
        @SerialName("output_tokens") val outputTokens: Long? = null,
    )

    // --- API nativa Gemini generateContent (Gemini web, #57) ---

    @Serializable
    private data class GeminiNativeRequest(
        val contents: List<GeminiContent>,
        val systemInstruction: GeminiSystemInstruction? = null,
        val tools: List<JsonObject>,
        val generationConfig: GeminiGenerationConfig,
    )

    @Serializable
    private data class GeminiGenerationConfig(
        val maxOutputTokens: Int,
        val thinkingConfig: GeminiThinkingConfig,
    )

    @Serializable
    private data class GeminiThinkingConfig(val thinkingBudget: Int)

    @Serializable
    private data class GeminiContent(val role: String, val parts: List<GeminiPart>)

    @Serializable
    private data class GeminiPart(val text: String)

    @Serializable
    private data class GeminiSystemInstruction(val parts: List<GeminiPart>)

    @Serializable
    private data class GeminiNativeResponse(
        val candidates: List<GeminiCandidate> = emptyList(),
        val usageMetadata: GeminiUsageMetadata? = null,
        val modelVersion: String? = null,
    )

    @Serializable
    private data class GeminiCandidate(
        val content: GeminiResponseContent? = null,
        /** `STOP` = finito; `MAX_TOKENS`, `SAFETY`, … = tagliato (B5). */
        val finishReason: String? = null,
    )

    @Serializable
    private data class GeminiResponseContent(val parts: List<GeminiResponsePart> = emptyList())

    @Serializable
    private data class GeminiResponsePart(val text: String? = null)

    @Serializable
    private data class GeminiUsageMetadata(
        val promptTokenCount: Long? = null,
        val candidatesTokenCount: Long? = null,
        val thoughtsTokenCount: Long? = null,
    )

    @Serializable
    private data class ChatResponse(
        val choices: List<Choice> = emptyList(),
        val usage: Usage? = null,
        val model: String? = null,
        val error: JsonElement? = null,
    )

    @Serializable
    private data class Choice(
        val message: ResponseMessage? = null,
        @SerialName("finish_reason") val finishReason: String? = null,
    )

    @Serializable
    private data class ResponseMessage(
        val content: String? = null,
        @SerialName("tool_calls") val toolCalls: List<ToolCall>? = null,
    )

    @Serializable
    private data class ToolCall(
        val id: String? = null,
        val type: String? = null,
        val function: FunctionCall? = null,
    )

    @Serializable
    private data class FunctionCall(val name: String? = null, val arguments: String? = null)

    @Serializable
    private data class Usage(
        @SerialName("prompt_tokens") val promptTokens: Long? = null,
        @SerialName("completion_tokens") val completionTokens: Long? = null,
        @SerialName("prompt_tokens_details") val promptTokensDetails: PromptTokensDetails? = null,
        @SerialName("completion_tokens_details") val completionTokensDetails: CompletionTokensDetails? = null,
        /** OpenRouter: `usage.server_tool_use.web_search_requests` conta le ricerche del server tool. */
        @SerialName("server_tool_use") val serverToolUse: ChatServerToolUse? = null,
        /** Il nome attuale dello stesso contatore. */
        @SerialName("server_tool_use_details") val serverToolUseDetails: ChatServerToolUse? = null,
    )

    @Serializable
    private data class ChatServerToolUse(
        @SerialName("web_search_requests") val webSearchRequests: Long? = null,
    )

    @Serializable
    private data class PromptTokensDetails(
        @SerialName("cached_tokens") val cachedTokens: Long? = null,
    )

    @Serializable
    private data class CompletionTokensDetails(
        @SerialName("reasoning_tokens") val reasoningTokens: Long? = null,
    )

    private companion object {
        const val CHAT_SEGMENT = "chat"
        const val COMPLETIONS_SEGMENT = "completions"
        const val RESPONSES_SEGMENT = "responses"
        const val MODELS_SEGMENT = "models"
        const val OPENAI_COMPAT_SEGMENT = "openai"
        const val GENERATE_CONTENT_ACTION = "generateContent"
        const val GOOG_API_KEY_HEADER = "x-goog-api-key"
        const val HEALTH_PING = "ping"
        /** «Could not finish the message because max_tokens…» e «Invalid 'max_output_tokens': … below minimum value». */
        val OUTPUT_CAP_TOO_LOW =
            Regex("max_tokens or model output limit|max_(completion_|output_)?tokens.*below minimum", RegexOption.IGNORE_CASE)
        /** Presente nei metadata del 403 di moderazione di OpenRouter. */
        const val MODERATION_MARK = "\"flagged_input\""
        val OPENAI_NONE_EFFORT = Regex("^gpt-(5\\.\\d|6)")
        const val MAX_OUTPUT_TOKENS = 2_048
        const val COMPILE_MAX_TOKENS = 8_192
        const val RESPONSES_MAX_OUTPUT_TOKENS = 2_048
        const val RESPONSES_MAX_TOOL_CALLS = 3
        const val GEMINI_MAX_OUTPUT_TOKENS = 2_048
        const val GEMINI_THINKING_BUDGET = 1_024
        const val REPLY_TOOL_MISSING = "reply_tool_missing"
        const val RESPONSES_COMPLETED = "completed"
        const val NO_LATCH = -1
        const val GEMINI_STOP = "STOP"

        /** Tetto ai passi dei server tool di una richiesta OpenRouter (come le ricerche delle altre vie web). */
        const val OPENROUTER_MAX_TOOL_CALLS = 3
        const val MAX_RESPONSE_BYTES = 512L * 1024L
        const val MAX_ERROR_BODY_BYTES = 16L * 1024L

        /** Il 400 che rifiuta `reasoning_effort: "none"` nomina il ragionamento («reasoning» o «thinking»). */
        val MANDATORY_REASONING = Regex("reasoning|thinking", RegexOption.IGNORE_CASE)
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        val FORCED_REPLY_CHOICE: JsonElement = buildJsonObject {
            put("type", "function")
            putJsonObject("function") { put("name", AgentMessageSupport.REPLY_TOOL) }
        }

        /** Server tool web di OpenRouter: `{"type":"openrouter:web_search"}`. Loop di ricerca interno lato OpenRouter. */
        val OPENROUTER_WEB_SEARCH_TOOL: JsonObject = buildJsonObject { put("type", "openrouter:web_search") }

        /** Tool web della Responses API OpenAI: `{"type":"web_search"}`. Loop di ricerca interno lato OpenAI. */
        val WEB_SEARCH_TOOL: JsonObject = buildJsonObject { put("type", "web_search") }

        /** Tool grounding dell'API nativa Gemini: `{"google_search":{}}`. Loop di ricerca interno lato Google. */
        val GOOGLE_SEARCH_TOOL: JsonObject = buildJsonObject { putJsonObject("google_search") {} }
    }
}
