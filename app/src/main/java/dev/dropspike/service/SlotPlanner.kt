package dev.dropspike.service

/**
 * Decides which accounts mine, given the "accounts mining at once" limit. Pure, so it's unit tested.
 *
 * Rules, in account order:
 *  - an account that can't mine (switched off, signed out, resting) is stopped;
 *  - free slots go to the first accounts that can mine;
 *  - when accounts are still waiting, a running account that has had nothing to mine for a while
 *    rests and hands its slot to the next waiting one.
 */
object SlotPlanner {

    data class Candidate(
        val key: String,
        /** Switched on and signed in. */
        val eligible: Boolean,
        /** Resting after having nothing to mine; not eligible until it's over. */
        val resting: Boolean,
        val running: Boolean,
        /** Running with nothing to mine for long enough to give up its slot. */
        val idle: Boolean,
    )

    data class Plan(
        val start: List<String>,
        val stop: List<String>,
        /** Stop and rest, so a waiting account can have the slot. */
        val rest: List<String>,
        /** Could mine but over the limit. */
        val waiting: List<String>,
    )

    fun plan(candidates: List<Candidate>, max: Int): Plan {
        val limit = max.coerceAtLeast(1)
        val stop = candidates.filter { it.running && (!it.eligible || it.resting) }.map { it.key }
        val runningOk = candidates.filter { it.running && it.eligible && !it.resting }
        // Over the limit (it was lowered): the lowest-priority runners stop and wait.
        val keep = runningOk.take(limit)
        val overflow = runningOk.drop(limit).map { it.key }
        val wanting = candidates.filter { !it.running && it.eligible && !it.resting }.toMutableList()

        val start = mutableListOf<String>()
        while (keep.size + start.size < limit && wanting.isNotEmpty()) start += wanting.removeAt(0).key

        // Idle runners give their slot to waiting accounts, idle lowest-priority first.
        val rest = mutableListOf<String>()
        val idle = keep.filter { it.idle }.reversed().toMutableList()
        while (wanting.isNotEmpty() && idle.isNotEmpty()) {
            rest += idle.removeAt(0).key
            start += wanting.removeAt(0).key
        }
        return Plan(start = start, stop = stop + overflow, rest = rest, waiting = overflow + wanting.map { it.key })
    }
}
