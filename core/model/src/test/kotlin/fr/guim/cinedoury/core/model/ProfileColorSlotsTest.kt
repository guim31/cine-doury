package fr.guim.cinedoury.core.model

import kotlin.test.Test
import kotlin.test.assertEquals

/** Two profiles of a device never share a colour, and keep theirs (U12). */
class ProfileColorSlotsTest {
    @Test
    fun `as many slots as colours in the design system`() {
        // `ProfileColors.palette` (`:core:designsystem`) holds one colour per slot.
        assertEquals(8, ProfileColorSlots.SLOTS)
    }

    @Test
    fun `every profile its own colour, up to eight`() {
        val ids = (1..8).map { "user-$it" }
        assertEquals(
            8,
            ProfileColorSlots
                .assign(ids)
                .values
                .toSet()
                .size,
        )
    }

    @Test
    fun `two ids that prefer the same colour get two`() {
        val first = "a"
        val clash =
            (0..1_000).map { "b$it" }.first {
                ProfileColorSlots.preferred(it) ==
                    ProfileColorSlots.preferred(first)
            }
        val slots = ProfileColorSlots.assign(listOf(first, clash))
        assertEquals(2, slots.values.toSet().size)
    }

    @Test
    fun `the same profiles always get the same colours, whatever their order`() {
        val ids = listOf("rose", "remi", "lea")
        assertEquals(ProfileColorSlots.assign(ids), ProfileColorSlots.assign(ids.reversed()))
        assertEquals(ProfileColorSlots.preferred("lea"), ProfileColorSlots.assign(listOf("lea"))["lea"])
    }
}
