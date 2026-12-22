package dev.argus.brain

import dev.argus.engine.brain.CapabilityManifest
import dev.argus.engine.brain.CompileResult
import dev.argus.engine.brain.WhitelistedContact
import dev.argus.engine.model.AutomationDraft
import dev.argus.engine.model.Trigger
import dev.argus.engine.safety.ReplyChannels

/**
 * Alias dei contatti in whitelist (D4). Al modello (cloud o bridge) non viaggia mai l'id reale della
 * conversazione (JID, hash di notifica): solo `contact_<n>`, con `n` posizione 1-based nella
 * whitelist del manifest. Dopo il compile, [restore] rimette l'id reale nella bozza PRIMA della
 * validazione locale. Un alias sconosciuto resta com'è: non è in whitelist e il validatore lo
 * rifiuta (`conversationId` fuori whitelist), quindi un modello che inventa un alias non ottiene
 * nulla.
 */
object ContactAliasMapper {
    private const val PREFIX = "contact_"

    fun aliasFor(index: Int): String = "$PREFIX${index + 1}"

    /**
     * Nome del contatto mostrato al modello. 0.8: la whitelist vale per (app, conversazione), quindi
     * fuori da WhatsApp il nome porta l'app e il package, così il trigger usa il package giusto. Per
     * WhatsApp e per gli id inseriti a mano resta il solo nome, come prima. Mai l'id reale.
     */
    fun modelDisplayName(contact: WhitelistedContact): String {
        val pkg = ReplyChannels.packageOf(contact.id) ?: return contact.displayName
        if (ReplyChannels.isWhatsApp(pkg)) return contact.displayName
        val app = ReplyChannels.appName(pkg) ?: return contact.displayName
        return "${contact.displayName} ($app, pkg $pkg)"
    }

    /** alias -> id reale, nell'ordine della whitelist del manifest. */
    fun aliasMap(contacts: List<WhitelistedContact>): Map<String, String> =
        contacts.mapIndexed { index, contact -> aliasFor(index) to contact.id }.toMap()

    /** Inizio e fine di una regola-intervallo. */
    fun restore(draft: AutomationDraft, contacts: List<WhitelistedContact>): AutomationDraft {
        val ids = aliasMap(contacts)
        val start = restore(draft.trigger, ids)
        val end = draft.exit?.let { restore(it.trigger, ids) }
        if (start === draft.trigger && end === draft.exit?.trigger) return draft
        return draft.copy(trigger = start, exit = draft.exit?.copy(trigger = end ?: draft.exit!!.trigger))
    }

    private fun restore(trigger: Trigger, ids: Map<String, String>): Trigger {
        if (trigger !is Trigger.Notification) return trigger
        val realId = trigger.conversationId?.let(ids::get) ?: return trigger
        return trigger.copy(conversationId = realId)
    }

    fun restore(result: CompileResult, manifest: CapabilityManifest): CompileResult {
        val draft = result.draft ?: return result
        return result.copy(draft = restore(draft, manifest.whitelistedContacts))
    }
}
