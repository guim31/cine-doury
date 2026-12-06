package fr.guim.cinedoury.core.designsystem.theme

import androidx.compose.ui.graphics.Color

/**
 * The colours of the profiles without a picture (relecture de l'interface, U12): eight clear,
 * well-separated hues, each readable under the white initial of the avatar (`ContrastTest`). The
 * gradients of the generated artwork, dark and close to one another, made two profiles starting with
 * the same letter look alike on « Qui regarde ? ». Which profile takes which: `ProfileColorSlots`
 * (`:core:model`), one slot per colour here.
 */
object ProfileColors {
    val palette: List<Color> =
        listOf(
            // Bleu, orange, rose, vert, violet, rouge, turquoise, jaune.
            Color(0xFF2F6FD6),
            Color(0xFFC2560F),
            Color(0xFFC23A72),
            Color(0xFF237A45),
            Color(0xFF7A45C9),
            Color(0xFFC62E2E),
            Color(0xFF117A7A),
            Color(0xFF9A6B00),
        )

    /** The colour of [slot] (from `ProfileColorSlots.assign`). */
    fun of(slot: Int): Color = palette[Math.floorMod(slot, palette.size)]
}
