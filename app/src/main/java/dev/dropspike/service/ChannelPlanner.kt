package dev.dropspike.service

/**
 * Picks the channel to watch when a game has several unfinished campaigns, some of which only count
 * on certain channels (Dec 2026: Tarkov's Winter Drops day 2 had ten drops on any channel and five more
 * only on battlestategames and huntpremier). Pure, so it's unit tested.
 *
 *  1. The channel that counts towards the most unfinished campaigns.
 *  2. When they can't be combined, the one that only counts on certain channels, while one of those is
 *     live, unless the campaign that counts anywhere would then run out of time.
 *  3. Then the campaign ending soonest, then the order the channels were given in.
 */
object ChannelPlanner {

    data class Goal(
        val id: String,
        /** Channels (lowercase) that count towards it; empty when any drops-enabled channel does. */
        val only: Set<String>,
        /** Minutes left to its next drop, and to its last. */
        val next: Int,
        val remaining: Int,
        val endsAtMs: Long,
    )

    data class Option(
        val login: String,
        /** Known to have drops on, so it counts towards campaigns that aren't tied to channels. */
        val dropsEnabled: Boolean,
    )

    /**
     * The goals [option] counts towards. [instead] holds what was seen while watching: (channel, goal) →
     * the goal Twitch counted there instead of it. That only holds while the other goal is unfinished.
     */
    fun covers(option: Option, goals: List<Goal>, instead: Map<Pair<String, String>, String> = emptyMap()): List<Goal> {
        val login = option.login.lowercase()
        return goals.filter { g ->
            (if (g.only.isEmpty()) option.dropsEnabled else login in g.only) &&
                instead[login to g.id].let { other -> other == null || goals.none { it.id == other } }
        }
    }

    /** The best of [options] (given in order of preference), or null when none counts towards any goal. */
    fun pick(options: List<Option>, goals: List<Goal>, now: Long, instead: Map<Pair<String, String>, String> = emptyMap()): Option? {
        // A campaign ending before its next drop could be earned isn't worth a channel, if anything else is.
        val worthwhile = goals.filter { now + it.next * MINUTE_MS <= it.endsAtMs }.ifEmpty { goals }
        val covered = options.map { it to covers(it, worthwhile, instead) }.filter { it.second.isNotEmpty() }
        val most = covered.maxOfOrNull { it.second.size } ?: return null
        val anywhere = worthwhile.filter { it.only.isEmpty() }
        return covered.filter { it.second.size == most }.minWithOrNull(
            compareBy(
                // Leaves out a campaign that has no time to spare.
                { (_, c) -> anywhere.any { it !in c && it.endsAtMs - now < (it.remaining + SPARE_MIN) * MINUTE_MS } },
                { (_, c) -> c.none { it.only.isNotEmpty() } },
                { (_, c) -> c.minOf { it.endsAtMs } },
            ),
        )?.first
    }

    private const val MINUTE_MS = 60_000L

    /** The choice is made again every 30 min, so keep more than that in hand before a deadline. */
    private const val SPARE_MIN = 90
}
