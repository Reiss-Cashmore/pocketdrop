package dev.dropspike.service

import dev.dropspike.data.ClaimEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClaimNoticeTest {
    private fun claim(drop: String, game: String = "Escape from Tarkov", campaign: String = "Winter Drops") =
        ClaimEntry(0, game, "1", campaign, drop, null, "CLAIMED", "a")

    @Test fun nothingClaimed() = assertNull(ClaimNotice.of(emptyList(), null))

    @Test fun oneReward() {
        assertEquals(ClaimNotice.Text("Claimed Drop 5", listOf("Escape from Tarkov · Winter Drops")), ClaimNotice.of(listOf(claim("Drop 5")), null))
    }

    @Test fun accountIsNamedWhenGiven() {
        assertEquals("Claimed Drop 5 on second", ClaimNotice.of(listOf(claim("Drop 5")), "second")?.title)
    }

    @Test fun missingOrRepeatedNamesLeaveNoGaps() {
        assertEquals(listOf("Holiday"), ClaimNotice.of(listOf(claim("Badge", game = "", campaign = "Holiday")), null)?.lines)
        assertEquals(listOf("Holiday"), ClaimNotice.of(listOf(claim("Badge", game = "Holiday", campaign = "Holiday")), null)?.lines)
    }

    @Test fun severalRewardsShareOneNotification() {
        assertEquals(
            ClaimNotice.Text("Claimed 2 rewards", listOf("Escape from Tarkov · Drop 1", "Marathon · Drop 2")),
            ClaimNotice.of(listOf(claim("Drop 1"), claim("Drop 2", game = "Marathon")), null),
        )
    }
}
