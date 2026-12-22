package dev.argus.engine.safety

/**
 * Riconosce il codice monouso (OTP) in un SMS o in una notifica, senza AI (`copy_to_clipboard` con
 * `extract: "OTP"`). Un numero vale solo se ha vicino una parola che lo presenta come codice; importi, date,
 * orari, telefoni e sconti restano fuori. Senza un candidato credibile non restituisce nulla.
 */
object OtpExtractor {
    /** Esito del Log quando il messaggio non porta un codice: neutro, non conta per gli avvisi di salute. */
    const val NO_CODE = "otp_none_in_message"

    private const val MAX_CHARS = 4_000
    private const val KEYWORD_REACH = 40
    private val YEARS = 1900..2099

    private val WEB_OTP = Regex("""(?m)^@[A-Za-z0-9.-]+\.[A-Za-z]{2,} #([A-Za-z0-9-]{4,10})(?: |\r?$)""")
    private val CANDIDATE = Regex(
        """(?<![\p{L}\p{N}])(?:G-)?([0-9]{3}[ -][0-9]{3}|[0-9]{4}[ -][0-9]{4}|[0-9]{4,8})(?![\p{L}\p{N}])""",
    )
    private val STRONG = Regex(
        """(?i)\b(?:otp|pin|password|passcode|codice (?:di )?(?:verifica|accesso|conferma|sicurezza)|""" +
            """(?:verification|security|access|confirmation|login) code)\b""",
    )
    private val WEAK = Regex("""(?i)\b(?:codice|code)\b""")
    private val DISCOUNT = Regex("""(?i)\b(?:sconto|sconti|promo\w*|coupon|offerta|offerte|saldi|discount|sale|offer)\b""")

    /** Ciò che precede il numero e lo rende altro: valuta, decimali, data, ora, prefisso, pezzo di telefono. */
    private val NOT_A_CODE_BEFORE = Regex("""(?i)(?:[€$£+]\s?|\b(?:eur|euro) ?|[0-9][.,/:-]|[0-9]{3,}[ -])$""")
    private val NOT_A_CODE_AFTER = Regex("""(?i)^(?:\s?[€$£%]|\s?(?:eur|euro)\b|[.,/:-][0-9]|[ -][0-9]{3,})""")

    fun extract(message: String): String? {
        val text = message.take(MAX_CHARS)
        WEB_OTP.find(text)?.let { return it.groupValues[1] }
        val strong = STRONG.findAll(text).map { it.range }.toList()
        if (strong.isEmpty() && DISCOUNT.containsMatchIn(text)) return null
        val candidates = CANDIDATE.findAll(text).filter { match ->
            !NOT_A_CODE_BEFORE.containsMatchIn(text.substring(0, match.range.first)) &&
                !NOT_A_CODE_AFTER.containsMatchIn(text.substring(match.range.last + 1))
        }.map { it.range to it.groupValues[1].filter(Char::isDigit) }.toList()

        closest(candidates, strong)?.let { return it }
        val weak = WEAK.findAll(text).map { it.range }.toList()
        // Un anno passa solo accanto a una parola forte.
        return closest(candidates.filterNot { (_, code) -> code.length == 4 && code.toInt() in YEARS }, weak)
    }

    private fun closest(candidates: List<Pair<IntRange, String>>, keywords: List<IntRange>): String? =
        candidates
            .mapNotNull { (range, code) ->
                val gap = keywords.minOfOrNull { keyword ->
                    if (keyword.last < range.first) range.first - keyword.last - 1 else keyword.first - range.last - 1
                }
                gap?.takeIf { it <= KEYWORD_REACH }?.let { it to code }
            }
            .minByOrNull { it.first }
            ?.second
}
