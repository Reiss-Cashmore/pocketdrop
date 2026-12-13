package dev.dropspike.service

import dev.dropspike.service.SlotPlanner.Candidate
import org.junit.Assert.assertEquals
import org.junit.Test

class SlotPlannerTest {

    private fun c(
        key: String,
        eligible: Boolean = true,
        resting: Boolean = false,
        running: Boolean = false,
        idle: Boolean = false,
    ) = Candidate(key, eligible, resting, running, idle)

    @Test
    fun startsFirstAccountsUpToTheLimit() {
        val plan = SlotPlanner.plan(listOf(c("a"), c("b"), c("c")), max = 2)
        assertEquals(listOf("a", "b"), plan.start)
        assertEquals(listOf("c"), plan.waiting)
        assertEquals(emptyList<String>(), plan.stop)
    }

    @Test
    fun keepsRunningAccountsAndFillsFreeSlots() {
        val plan = SlotPlanner.plan(listOf(c("a"), c("b", running = true), c("c")), max = 2)
        assertEquals(listOf("a"), plan.start)
        assertEquals(listOf("c"), plan.waiting)
    }

    @Test
    fun stopsSwitchedOffSignedOutAndRestingRunners() {
        val plan = SlotPlanner.plan(
            listOf(c("a", eligible = false, running = true), c("b", resting = true, running = true), c("c")),
            max = 4,
        )
        assertEquals(listOf("a", "b"), plan.stop)
        assertEquals(listOf("c"), plan.start)
    }

    @Test
    fun loweredLimitStopsLowestPriorityRunnersWithoutRestartingThem() {
        val plan = SlotPlanner.plan(listOf(c("a", running = true), c("b", running = true), c("c", running = true)), max = 1)
        assertEquals(emptyList<String>(), plan.start)
        assertEquals(listOf("b", "c"), plan.stop)
        assertEquals(listOf("b", "c"), plan.waiting)
    }

    @Test
    fun idleRunnerHandsItsSlotToAWaitingAccount() {
        val plan = SlotPlanner.plan(
            listOf(c("a", running = true, idle = true), c("b", running = true, idle = true), c("c")),
            max = 2,
        )
        // Lowest-priority idle runner rests first.
        assertEquals(listOf("b"), plan.rest)
        assertEquals(listOf("c"), plan.start)
        assertEquals(emptyList<String>(), plan.waiting)
    }

    @Test
    fun idleRunnerKeepsItsSlotWhenNobodyIsWaiting() {
        val plan = SlotPlanner.plan(listOf(c("a", running = true, idle = true), c("b", eligible = false)), max = 2)
        assertEquals(emptyList<String>(), plan.rest)
        assertEquals(emptyList<String>(), plan.start)
    }

    @Test
    fun limitBelowOneIsTreatedAsOne() {
        val plan = SlotPlanner.plan(listOf(c("a"), c("b")), max = 0)
        assertEquals(listOf("a"), plan.start)
        assertEquals(listOf("b"), plan.waiting)
    }
}
