package dev.dropspike.service

import dev.dropspike.twitch.RewardCampaign
import dev.dropspike.twitch.RewardGroup
import dev.dropspike.twitch.WatchedGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RewardWatchTest {
    private val tarkov = WatchedGame("1", "Escape from Tarkov", "escape-from-tarkov")
    private val fallout = WatchedGame("2", "Fallout 76", "fallout-76")
    private val events = WatchedGame("3", "Special Events", "special-events")
    private val watched = listOf(tarkov, fallout, events)

    private fun reward(id: String, name: String, game: String = "", brand: String = "", summary: String = "") = RewardCampaign(
        id = id, name = name, brand = brand, game = game, gameSlug = null, startsAtMs = 0, endsAtMs = Long.MAX_VALUE,
        minutesGoal = 20, subsGoal = 0, rewards = emptyList(), imageUrl = null, url = null, summary = summary,
        groups = listOf(RewardGroup("g-$id", 20, 0, emptyList())),
    )

    @Test fun sitewideRewardIsNotMinedWithoutAChoice() {
        val r = reward("a", "Pokemon Evolutions")
        val confirmed = RewardWatch.State(game = "Special Events")
        assertNull(RewardWatch.gameFor(r, watched, emptyMap()))
        assertEquals("Special Events", RewardWatch.suggest(r, watched, confirmed))
    }

    @Test fun rewardNamingAGameIsStillOptIn() {
        val r = reward("b", "Fallout 76: World Pets", game = "Fallout 76")
        assertNull(RewardWatch.gameFor(r, watched, emptyMap()))
        assertEquals("Fallout 76", RewardWatch.suggest(r, watched, null))
    }

    @Test fun userChoiceIsMined() {
        val r = reward("c", "Pokemon Evolutions")
        assertEquals(events, RewardWatch.gameFor(r, watched, mapOf("c" to "Special Events")))
        assertNull(RewardWatch.gameFor(r, watched, mapOf("c" to "")))
        assertNull(RewardWatch.gameFor(r, watched, mapOf("c" to "Removed Game")))
    }

    @Test fun suggestionGoesFirstInThePicker() {
        assertEquals(listOf(events, tarkov, fallout), RewardWatch.pickerOrder(watched, "Special Events"))
        assertEquals(watched, RewardWatch.pickerOrder(watched, null))
        assertEquals(watched, RewardWatch.pickerOrder(watched, "Pokemon"))
    }

    @Test fun unwatchedNamedGameIsStillSuggested() {
        assertEquals("Pokemon", RewardWatch.suggest(reward("d", "Holiday", game = "Pokemon"), watched, null))
    }

    @Test fun textMentionIsSuggested() {
        assertEquals("Fallout 76", RewardWatch.suggest(reward("e", "Pets", summary = "Watch any Fallout 76 stream"), watched, null))
        assertNull(RewardWatch.suggest(reward("f", "Pokémon Holiday Collection", brand = "Pokemon"), watched, null))
    }
}
