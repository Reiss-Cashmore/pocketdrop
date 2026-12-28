package dev.dropspike.service

import dev.dropspike.service.ChannelPlanner.Goal
import dev.dropspike.service.ChannelPlanner.Option
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChannelPlannerTest {
    private val hour = 3_600_000L
    private val special = setOf("battlestategames", "huntpremier")

    // Tarkov, 28 Dec 2026: 593 min left of the main set, 300 of the channel-only one, both ending in 17 h.
    private fun main(remaining: Int = 593, ends: Long = 17 * hour) = Goal("main", emptySet(), 53, remaining, ends)
    private fun only(remaining: Int = 300, ends: Long = 17 * hour) = Goal("only", special, 60, remaining, ends)

    private val pestily = Option("pestily", true)
    private val hunt = Option("HuntPremier", true)
    private val huntNotListed = Option("huntpremier", false)

    private fun pick(options: List<Option>, goals: List<Goal>, instead: Map<Pair<String, String>, String> = emptyMap()) =
        ChannelPlanner.pick(options, goals, 0L, instead)

    @Test fun channelCountingTowardsBothWinsOverTheBiggerOne() {
        assertEquals(hunt, pick(listOf(pestily, hunt), listOf(main(), only())))
    }

    @Test fun anyChannelWhenTheSpecialOnesAreOffline() {
        assertEquals(pestily, pick(listOf(pestily), listOf(main(), only())))
    }

    @Test fun onlyTheChannelOnlyCampaignIsLeft() {
        assertEquals(hunt, pick(listOf(pestily, hunt), listOf(only())))
        assertNull(pick(listOf(pestily), listOf(only())))
    }

    @Test fun orderIsKeptWhenChannelsAreEqual() {
        assertEquals(pestily, pick(listOf(pestily, hunt), listOf(main())))
    }

    @Test fun channelOnlyCampaignFirstWhenTheyCannotBeCombined() {
        assertEquals(huntNotListed, pick(listOf(pestily, huntNotListed), listOf(main(), only())))
    }

    @Test fun mainCampaignFirstWhenItWouldRunOutOfTime() {
        assertEquals(pestily, pick(listOf(pestily, huntNotListed), listOf(main(ends = 11 * hour), only(ends = 11 * hour))))
    }

    @Test fun oneAtATimeIsLearntAndForgottenWhenTheOtherFinishes() {
        val mainInstead = mapOf(("huntpremier" to "only") to "main")
        assertEquals(listOf("main"), ChannelPlanner.covers(hunt, listOf(main(), only()), mainInstead).map { it.id })
        assertEquals(listOf("only"), ChannelPlanner.covers(hunt, listOf(only()), mainInstead).map { it.id })
        assertEquals(hunt, pick(listOf(pestily, hunt), listOf(only()), mainInstead))
    }

    @Test fun mainCampaignGetsItsOwnChannelWhenTheSpecialOneCountsAlone() {
        val onlyInstead = mapOf(("huntpremier" to "main") to "only")
        assertEquals(hunt, pick(listOf(pestily, hunt), listOf(main(), only()), onlyInstead))
        assertEquals(pestily, pick(listOf(pestily, hunt), listOf(main(ends = 11 * hour), only()), onlyInstead))
    }

    @Test fun campaignEndingBeforeItsNextDropIsIgnored() {
        assertEquals(pestily, pick(listOf(pestily, huntNotListed), listOf(main(), only(ends = hour / 2))))
        assertEquals(huntNotListed, pick(listOf(huntNotListed), listOf(only(ends = hour / 2))))
    }
}
