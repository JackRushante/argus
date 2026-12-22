package dev.argus.data.backup

import dev.argus.engine.model.StateValueType
import android.net.Uri
import dev.argus.engine.model.AutomationId
import dev.argus.engine.model.AutomationStatus
import dev.argus.engine.model.CreatedBy
import dev.argus.engine.model.ConfidentialityLabel
import dev.argus.engine.model.IntegrityLabel
import dev.argus.engine.model.toDraft
import dev.argus.engine.runtime.AutomationStore
import dev.argus.engine.safety.DraftId
import dev.argus.engine.safety.DraftWriteResult
import dev.argus.engine.safety.NewDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.UUID

/** Inserimento di più bozze in una sola transazione (una sola notifica alle liste che le osservano). */
fun interface BulkDraftWriter {
    /** Una voce per ogni [NewDraft], nello stesso ordine. Tutto dentro una transazione. */
    suspend fun createAll(newDrafts: List<NewDraft>): List<DraftWriteResult>

    /**
     * 0.7.2: come [createAll], con le etichette di ogni bozza (per id). Le etichette non entrano nella bozza né
     * nella sua impronta; chi non sa conservarle le ignora (default).
     */
    suspend fun createAll(
        newDrafts: List<NewDraft>,
        labels: Map<DraftId, List<String>>,
    ): List<DraftWriteResult> = createAll(newDrafts)
}

/** Esporta e importa le regole. Il confine usato da Impostazioni. */
interface RulesBackup {
    suspend fun export(destination: Uri, stripPersonalData: Boolean): ExportOutcome

    /** Un file cifrato risponde [BackupFailure.PASSPHRASE_REQUIRED]: si richiama [importEncrypted]. */
    suspend fun import(source: Uri): ImportOutcome

    /**
     * Import di un file cifrato (`.argusbackup`) con la passphrase dell'utente; poi tutto come [import].
     * La passphrase non viene conservata; il chiamante azzera l'array dopo la chiamata.
     */
    suspend fun importEncrypted(source: Uri, passphrase: CharArray): ImportOutcome

    /**
     * 0.7.2: legge un documento con il limite dell'import (oltre: [BackupFailure.FILE_TOO_LARGE], senza
     * leggerlo tutto), per mostrarne l'anteprima prima di importare.
     */
    suspend fun read(source: Uri): DocumentRead

    /**
     * 0.7.2: importa byte già in memoria (testo incollato o ricevuto, file letto, modello): stesso limite,
     * stessa decodifica stretta e stesse bozze `IMPORT` di [import]. Non arma nulla. Un backup cifrato
     * risponde [BackupFailure.PASSPHRASE_REQUIRED]: si importa solo da Sistema, con la passphrase.
     */
    suspend fun importBytes(bytes: ByteArray): ImportOutcome

    /** 0.7.2: cosa importerebbe [importBytes] con gli stessi byte, senza scrivere nulla. */
    fun preview(bytes: ByteArray): ImportPreview
}

/** 0.8: modalità e valori conservati per il backup (Room in produzione). */
interface BackupStateAccess {
    /** Lo stato completo: tutte le modalità, quella attiva e tutti i valori con le loro etichette. */
    suspend fun export(): BackupState

    /** Ripristino additivo (vedi `RoomUserModeStore.restore` e `RoomStoredValueStore.restore`). */
    suspend fun restore(state: BackupState)
}

/** Derivazione della chiave di un file cifrato: lenta (600 000 iterazioni), fuori dal thread principale. */
fun interface BackupKeyDeriver {
    suspend fun derive(passphrase: CharArray, salt: ByteArray): ByteArray
}

val DefaultBackupKeyDeriver = BackupKeyDeriver { passphrase, salt ->
    withContext(Dispatchers.Default) { BackupKeyDerivation.derive(passphrase, salt) }
}

/**
 * Backup delle regole su file.
 *
 * Export: legge dallo store le regole approvate (armate o disattivate) e quelle «da rivedere» e le
 * scrive come bozze tipate ([toDraft], l'unica copia da `Automation` a `AutomationDraft`).
 *
 * Import: ogni regola valida diventa una bozza in attesa di approvazione, passando dal repository delle
 * bozze come quelle della chat (`createdBy = IMPORT`). Il servizio non arma, non tocca le regole
 * esistenti e non scrive nella whitelist dei contatti: quel che la bozza cita lo giudica il
 * `DraftValidator` quando l'utente apre l'approvazione.
 */
class RulesBackupService(
    private val automations: AutomationStore,
    private val drafts: BulkDraftWriter,
    private val documents: BackupDocumentIo,
    private val appVersion: () -> String?,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val keyDeriver: BackupKeyDeriver = DefaultBackupKeyDeriver,
    /**
     * 0.7.2: etichette per id di regola (`RoomRuleLabelStore.snapshot`). Viaggiano nell'export completo; la
     * versione da condividere senza dati personali non le scrive (un'etichetta può dire «Moglie»).
     */
    private val labels: suspend () -> Map<String, List<String>> = { emptyMap() },
    /**
     * 0.8: modalità e valori conservati. L'export completo li scrive; quello senza dati personali solo i nomi
     * delle modalità. Si ripristinano soltanto da [import] e [importEncrypted] (file scelto in Sistema), mai da
     * [importBytes] (testo incollato o ricevuto da un'altra app). Da un file in chiaro, che chiunque può
     * modificare, ogni valore torna TAINTED; da un backup cifrato con la passphrase dell'utente le etichette
     * restano quelle salvate. Null = nessuno stato (test e caller precedenti).
     */
    private val state: BackupStateAccess? = null,
) : RulesBackup {

    override suspend fun export(destination: Uri, stripPersonalData: Boolean): ExportOutcome {
        // Il file di «Esporta» è sempre in chiaro: nessun valore SECRET.
        val built = when (val result = build(stripPersonalData, sealed = false)) {
            is BuiltBackup.Failed -> return ExportOutcome.Failed(result.failure)
            is BuiltBackup.Ready -> result
        }
        return try {
            documents.write(destination, built.bytes)
            ExportOutcome.Done(exported = built.exported, skipped = built.skipped)
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            ExportOutcome.Failed(BackupFailure.WRITE_FAILED)
        } catch (_: RuntimeException) {
            // SecurityException / IllegalArgumentException di un provider di documenti.
            ExportOutcome.Failed(BackupFailure.WRITE_FAILED)
        }
    }

    /**
     * Il testo dell'export COMPLETO (con i dati personali), lo stesso di «Esporta» senza l'opzione: è
     * quello che il backup automatico cifra. Solo questo testo porta i valori conservati SECRET: chi lo chiama
     * lo scrive SOLO cifrato con la passphrase dell'utente (AutoBackupRunner).
     */
    suspend fun buildFullBackup(): BuiltBackup = build(stripPersonalData = false, sealed = true)

    /**
     * [sealed] = il testo finisce in un file cifrato con la passphrase: solo allora entrano i valori SECRET.
     * In ogni file in chiaro un valore SECRET manca del tutto (chiave compresa): al ripristino è una chiave
     * assente, quindi UNKNOWN, mai un valore inventato.
     */
    private suspend fun build(stripPersonalData: Boolean, sealed: Boolean): BuiltBackup {
        val all = try {
            automations.all()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return BuiltBackup.Failed(BackupFailure.WRITE_FAILED)
        }
        val exportable = all.filter { it.isBackupExportable() }
        if (exportable.isEmpty()) return BuiltBackup.Failed(BackupFailure.NOTHING_TO_EXPORT)
        if (exportable.size > RulesBackupFormat.MAX_RULES) {
            return BuiltBackup.Failed(BackupFailure.EXPORT_TOO_LARGE)
        }
        // «Da rivedere» ma illeggibili (segnaposto senza azioni) non hanno nulla da esportare.
        val skipped = all.count { it.status in CANDIDATE_STATUSES } - exportable.size
        // Le etichette sono organizzazione: se non si leggono, il backup delle regole si fa lo stesso.
        val labelsById = if (stripPersonalData) {
            emptyMap()
        } else {
            try {
                labels()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyMap()
            }
        }

        val rules = exportable.map { automation ->
            val draft = automation.toDraft()
            BackupRule(
                enabled = automation.status == AutomationStatus.ARMED && automation.enabled,
                draft = if (stripPersonalData) PersonalDataStripper.strip(draft) else draft,
                labels = labelsById[automation.id.value].orEmpty(),
            )
        }
        // 0.8: come le etichette, uno stato illeggibile non impedisce il backup delle regole.
        val fullState = try {
            state?.export() ?: BackupState()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            BackupState()
        }
        val exportedState = when {
            stripPersonalData -> BackupState(modes = fullState.modes)
            sealed -> fullState
            else -> fullState.copy(values = fullState.values.filter { it.confidentiality != ConfidentialityLabel.SECRET })
        }
        val bytes = RulesBackupCodec.encode(
            rules = rules,
            exportedAt = Instant.ofEpochMilli(nowMillis()).toString(),
            appVersion = appVersion() ?: "unknown",
            state = exportedState,
        ).toByteArray(Charsets.UTF_8)
        if (bytes.size > RulesBackupFormat.MAX_FILE_BYTES) {
            return BuiltBackup.Failed(BackupFailure.EXPORT_TOO_LARGE)
        }
        return BuiltBackup.Ready(bytes, exported = rules.size, skipped = skipped)
    }

    override suspend fun import(source: Uri): ImportOutcome {
        val bytes = when (val read = readImport(source)) {
            is ImportRead.Failed -> return ImportOutcome.Failed(read.failure)
            is ImportRead.Bytes -> read.bytes
        }
        if (EncryptedBackupFormat.hasMagic(bytes)) return ImportOutcome.Failed(BackupFailure.PASSPHRASE_REQUIRED)
        return importParsed(bytes, StateRestore.UNTRUSTED_LABELS)
    }

    override suspend fun read(source: Uri): DocumentRead = when (val read = readImport(source)) {
        is ImportRead.Failed -> DocumentRead.Failed(read.failure)
        is ImportRead.Bytes -> DocumentRead.Bytes(read.bytes)
    }

    override suspend fun importEncrypted(source: Uri, passphrase: CharArray): ImportOutcome {
        val bytes = when (val read = readImport(source)) {
            is ImportRead.Failed -> return ImportOutcome.Failed(read.failure)
            is ImportRead.Bytes -> read.bytes
        }
        val salt = when (val header = EncryptedBackupFormat.header(bytes)) {
            // Non cifrato (il file è cambiato dopo la scelta): si importa come sempre.
            EncryptedBackupFormat.Header.WrongMagic -> return importParsed(bytes, StateRestore.UNTRUSTED_LABELS)
            EncryptedBackupFormat.Header.Truncated -> return ImportOutcome.Failed(BackupFailure.ENCRYPTED_DAMAGED)
            is EncryptedBackupFormat.Header.Valid -> header.salt
        }
        val key = try {
            keyDeriver.derive(passphrase, salt)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return ImportOutcome.Failed(BackupFailure.WRONG_PASSPHRASE)
        }
        val opened = try {
            EncryptedBackupFormat.open(bytes, key)
        } finally {
            key.fill(0)
        }
        return when (opened) {
            // Il file si è aperto con la passphrase dell'utente (AEAD): le etichette salvate valgono.
            is EncryptedBackupFormat.Opened.Plain -> importParsed(opened.bytes, StateRestore.TRUSTED_LABELS)
            EncryptedBackupFormat.Opened.WrongKeyOrDamaged -> ImportOutcome.Failed(BackupFailure.WRONG_PASSPHRASE)
            EncryptedBackupFormat.Opened.Truncated -> ImportOutcome.Failed(BackupFailure.ENCRYPTED_DAMAGED)
            EncryptedBackupFormat.Opened.WrongMagic -> importParsed(bytes, StateRestore.UNTRUSTED_LABELS)
        }
    }

    /** 0.8: se e come ripristinare modalità e valori conservati di un file importato. */
    private enum class StateRestore { NONE, UNTRUSTED_LABELS, TRUSTED_LABELS }

    private sealed interface ImportRead {
        class Bytes(val bytes: ByteArray) : ImportRead
        data class Failed(val failure: BackupFailure) : ImportRead
    }

    /**
     * Legge il file scelto. Il limite è quello di sempre per un file in chiaro; un file cifrato può
     * superarlo solo dei byte dell'intestazione e del tag.
     */
    private suspend fun readImport(source: Uri): ImportRead {
        val read = try {
            documents.read(source, RulesBackupFormat.MAX_FILE_BYTES + EncryptedBackupFormat.OVERHEAD_BYTES)
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            return ImportRead.Failed(BackupFailure.READ_FAILED)
        } catch (_: RuntimeException) {
            return ImportRead.Failed(BackupFailure.READ_FAILED)
        }
        val bytes = read ?: return ImportRead.Failed(BackupFailure.FILE_TOO_LARGE)
        if (!EncryptedBackupFormat.hasMagic(bytes) && bytes.size > RulesBackupFormat.MAX_FILE_BYTES) {
            return ImportRead.Failed(BackupFailure.FILE_TOO_LARGE)
        }
        return ImportRead.Bytes(bytes)
    }

    override fun preview(bytes: ByteArray): ImportPreview {
        val parsed = when (val outcome = parse(bytes)) {
            is Parsed.Failed -> return ImportPreview.Rejected(outcome.failure)
            is Parsed.Rules -> outcome
        }
        return ImportPreview.Ready(
            ruleNames = parsed.accepted.map { displayName(it.draft.name) },
            discarded = parsed.discarded,
            sizeBytes = bytes.size,
        )
    }

    /** Testo incollato o ricevuto da un'altra app: solo regole, mai modalità o valori conservati. */
    override suspend fun importBytes(bytes: ByteArray): ImportOutcome = importParsed(bytes, StateRestore.NONE)

    private suspend fun importParsed(bytes: ByteArray, restore: StateRestore): ImportOutcome {
        val parsed = when (val outcome = parse(bytes)) {
            is Parsed.Failed -> return ImportOutcome.Failed(outcome.failure)
            is Parsed.Rules -> outcome
        }
        restoreState(parsed.state, restore)
        val accepted = parsed.accepted
        val discarded = LinkedHashMap(parsed.discarded)
        fun discard(reason: RuleDiscardReason) {
            discarded[reason] = (discarded[reason] ?: 0) + 1
        }

        val at = nowMillis()
        val newDrafts = accepted.map { rule ->
            NewDraft(
                id = DraftId(newId()),
                automationId = AutomationId(newId()),
                draft = rule.draft,
                createdBy = CreatedBy.IMPORT,
                priority = 0,
                atMillis = at,
                expectedAutomationFingerprint = null,
            )
        }
        // 0.7.2: le etichette viaggiano accanto alla bozza, mai dentro: la bozza e la sua impronta non cambiano.
        val labelsByDraft = newDrafts.zip(accepted)
            .filter { (_, rule) -> rule.labels.isNotEmpty() }
            .associate { (draft, rule) -> draft.id to rule.labels }
        val results: List<DraftWriteResult> = if (newDrafts.isEmpty()) {
            emptyList()
        } else {
            try {
                drafts.createAll(newDrafts, labelsByDraft)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return ImportOutcome.Failed(BackupFailure.SAVE_FAILED)
            }
        }
        val draftIds = ArrayList<String>(results.size)
        for (result in results) {
            if (result is DraftWriteResult.Saved) draftIds += result.snapshot.id.value else discard(RuleDiscardReason.NOT_SAVED)
        }
        return ImportOutcome.Done(ImportSummary(imported = draftIds.size, discarded = discarded), draftIds)
    }

    /** Modalità e valori sono un'aggiunta: se il ripristino non riesce, le bozze delle regole restano. */
    private suspend fun restoreState(fileState: BackupState, restore: StateRestore) {
        val target = state ?: return
        if (restore == StateRestore.NONE || fileState.isEmpty) return
        // La passphrase dice chi può aprire il file, non chi ha scritto i testi: un testo è sempre dato esterno.
        // Numeri e sì/no di un backup cifrato tengono la loro etichetta.
        val restored = fileState.copy(
            values = fileState.values.map { value ->
                if (restore == StateRestore.TRUSTED_LABELS && value.type != StateValueType.TEXT) value
                else value.copy(integrity = IntegrityLabel.TAINTED)
            },
        )
        try {
            target.restore(restored)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Unit
        }
    }

    private sealed interface Parsed {
        data class Failed(val failure: BackupFailure) : Parsed
        data class Rules(
            val accepted: List<BackupRule>,
            val discarded: Map<RuleDiscardReason, Int>,
            val state: BackupState = BackupState(),
        ) : Parsed
    }

    /** Limite, UTF-8 stretto e decodifica stretta: l'unica lettura del contenuto, per l'import e l'anteprima. */
    private fun parse(bytes: ByteArray): Parsed {
        // Il limite si controlla prima di guardare il contenuto, qualunque sia la provenienza dei byte.
        if (bytes.size > RulesBackupFormat.MAX_FILE_BYTES) return Parsed.Failed(BackupFailure.FILE_TOO_LARGE)
        // Un backup cifrato non si legge senza passphrase: lo si dice, non lo si scambia per un file rovinato.
        if (EncryptedBackupFormat.hasMagic(bytes)) return Parsed.Failed(BackupFailure.PASSPHRASE_REQUIRED)
        val text = decodeUtf8(bytes) ?: return Parsed.Failed(BackupFailure.NOT_JSON)
        val decoded = when (val result = RulesBackupCodec.decode(text)) {
            is DecodedBackup.Rejected -> return Parsed.Failed(result.failure)
            is DecodedBackup.Entries -> result
        }
        val entries = decoded.entries
        val discarded = linkedMapOf<RuleDiscardReason, Int>()
        val accepted = ArrayList<BackupRule>(entries.size)
        for (entry in entries) {
            when (entry) {
                is DecodedEntry.Rule -> accepted += entry.rule
                is DecodedEntry.Discarded -> discarded[entry.reason] = (discarded[entry.reason] ?: 0) + 1
            }
        }
        return Parsed.Rules(accepted, discarded, decoded.state)
    }

    private fun decodeUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    companion object {
        /** Lunghezza massima di un nome mostrato in anteprima (come il limite del validatore). */
        const val PREVIEW_NAME_CHARS = 120

        /**
         * Il nome di una regola ricevuta, per la sola anteprima: via i caratteri di controllo e quelli che
         * invertono la direzione del testo (potrebbero far leggere un nome diverso), spazi compattati, al
         * massimo [PREVIEW_NAME_CHARS] caratteri. Il nome della bozza resta quello del file.
         */
        fun displayName(name: String): String {
            val clean = buildString(name.length) {
                name.forEach { char ->
                    when {
                        char in BIDI_CONTROLS -> Unit
                        char.isISOControl() -> append(' ')
                        else -> append(char)
                    }
                }
            }.replace(Regex("\\s+"), " ").trim()
            return if (clean.length <= PREVIEW_NAME_CHARS) clean else clean.take(PREVIEW_NAME_CHARS - 1).trimEnd() + "…"
        }

        private val BIDI_CONTROLS: Set<Char> =
            ('‪'..'‮').toSet() + ('⁦'..'⁩').toSet() + setOf('‎', '‏', '؜')

        private val CANDIDATE_STATUSES = setOf(
            AutomationStatus.ARMED,
            AutomationStatus.DISABLED,
            AutomationStatus.NEEDS_REVIEW,
        )
    }
}
