package dev.argus.engine.model

import java.net.URI

/**
 * Come il template di un `open_url` compone il sito che si apre (0.8.2, AS-11): chi approva legge un sito, e una
 * variabile attaccata al suo nome lo può cambiare (`https://example.com${x}` con `.evil.tld/`).
 */
sealed interface UrlSite {
    /** Sito scritto nel template: le variabili vengono dopo (percorso, porta) e non lo possono cambiare. */
    data class Fixed(val host: String?) : UrlSite

    /** Il sito intero è una variabile: si decide allo scatto. */
    data object Variable : UrlSite

    /** Una variabile è attaccata al nome del sito: prima di lei c'è [prefix], dopo [suffix]. */
    data class Glued(val prefix: String, val suffix: String) : UrlSite {
        /** Il sito [host] è ancora quello che il template lascia leggere. */
        fun keeps(host: String?): Boolean {
            if (host == null) return false
            // `https://app${x}`: niente dopo il nome scritto. `https://${x}.example.com`: un suo sottodominio.
            if (suffix.isEmpty()) return host.equals(prefix, ignoreCase = true)
            return suffix.startsWith('.') && host.length >= prefix.length + suffix.length &&
                host.startsWith(prefix, ignoreCase = true) && host.endsWith(suffix, ignoreCase = true)
        }
    }

    companion object {
        /** Null se il template non ha variabili o non ha forma di URL. */
        fun of(template: String): UrlSite? {
            if (!InterpolationPolicy.containsInterpolation(template)) return null
            val start = template.indexOf("://").takeIf { it > 0 }?.plus(3) ?: return null
            val end = template.indexOfAny(charArrayOf('/', '?', '#'), start).takeIf { it >= 0 } ?: template.length
            val authority = template.substring(start, end)
            val first = authority.indexOf(OPEN)
            if (first < 0) return Fixed(hostOf(template.substring(0, end)))
            val prefix = authority.substring(0, first)
            // `https://example.com:${port}/`: la variabile è la porta, il sito è già chiuso.
            if (prefix.contains(':')) return Fixed(hostOf(template.substring(0, start) + prefix.substringBeforeLast(':')))
            val suffix = authority.substring(authority.lastIndexOf('}') + 1).substringBefore(':')
            return if (suffix.isEmpty() && (prefix.isEmpty() || prefix.equals("www.", ignoreCase = true))) {
                Variable
            } else {
                Glued(prefix, suffix)
            }
        }

        /** Le variabili che stanno nel sito del template. */
        fun variablesIn(template: String): Set<String> {
            val start = template.indexOf("://").takeIf { it > 0 }?.plus(3) ?: return emptySet()
            val end = template.indexOfAny(charArrayOf('/', '?', '#'), start).takeIf { it >= 0 } ?: template.length
            return InterpolationPolicy.references(template).filter { it.range.first in start until end }
                .mapTo(linkedSetOf()) { it.name }
        }

        fun hostOf(url: String): String? = runCatching { URI(url).host }.getOrNull()

        private const val OPEN = "\${"
    }
}
