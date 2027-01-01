package dev.dropspike.service

import dev.dropspike.data.ClaimEntry

/** The wording of the "reward claimed" notification. Pure, so it's unit tested. */
object ClaimNotice {
    data class Text(val title: String, val lines: List<String>)

    /** [account] is named only when the app has several. Null when there is nothing to say. */
    fun of(claims: List<ClaimEntry>, account: String?): Text? {
        val suffix = account?.let { " on $it" }.orEmpty()
        val only = claims.singleOrNull()
        return when {
            claims.isEmpty() -> null
            only != null -> Text("Claimed ${only.drop}$suffix", listOf(listOf(only.game, only.campaign).filter { it.isNotBlank() }.distinct().joinToString(" · ")))
            else -> Text("Claimed ${claims.size} rewards$suffix", claims.map { c -> listOf(c.game, c.drop).filter { it.isNotBlank() }.joinToString(" · ") })
        }
    }
}
