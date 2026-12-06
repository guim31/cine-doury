package fr.guim.cinedoury.core.model

/**
 * Which of [SLOTS] colours each profile of a device takes (relecture de l'interface, U12): never the
 * same for two profiles while there are no more profiles than colours. Stable: each profile takes its
 * [preferred] slot, in the order of the ids, or the next one free; the same profiles always get the
 * same colours, whatever their order on screen. The colours themselves are in the design system.
 */
object ProfileColorSlots {
    const val SLOTS = 8

    /** The slot of the profile [id] when no other takes it. */
    fun preferred(id: String): Int = Math.floorMod(id.hashCode(), SLOTS)

    fun assign(ids: Collection<String>): Map<String, Int> {
        val taken = mutableSetOf<Int>()
        return ids.distinct().sorted().associateWith { id ->
            if (taken.size == SLOTS) taken.clear()
            var slot = preferred(id)
            while (slot in taken) slot = (slot + 1) % SLOTS
            taken += slot
            slot
        }
    }
}
