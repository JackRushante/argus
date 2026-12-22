package dev.argus.nav

/** Che cosa fare quando un avviso chiede il Dettaglio di una regola. */
internal enum class DetailNavigation { OPEN, STAY, REPLACE }

/** [openRuleId] è la regola del Dettaglio in cima allo stack, null se in cima c'è altro. */
internal fun detailNavigation(openRuleId: String?, targetId: String): DetailNavigation = when (openRuleId) {
    null -> DetailNavigation.OPEN
    targetId -> DetailNavigation.STAY
    else -> DetailNavigation.REPLACE
}
