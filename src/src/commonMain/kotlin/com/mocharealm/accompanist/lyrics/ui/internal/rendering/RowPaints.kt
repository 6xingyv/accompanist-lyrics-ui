package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import com.mocharealm.accompanist.lyrics.ui.internal.effects.LyricsGlowBlurEffects

internal const val FocusedRowUnlitAlpha = 0.2f

/** Color-dependent paints are cached; playback selects a shadow without allocating one. */
internal class RowPaints(color: Color) {
    val glyphTint = color.takeIf { it != Color.White && it != Color.Unspecified }
        ?.let { ColorFilter.tint(it.copy(alpha = 1f), BlendMode.SrcIn) }
    val glyphAlpha = if (color == Color.Unspecified) 1f else color.alpha

    val shadows by lazy {
        Array(65) { index ->
            val strength = index / 64f
            Shadow(color.copy(alpha = color.alpha * 0.4f * strength), Offset.Zero, 10f * strength)
        }
    }
    val blurEffects get() = LyricsGlowBlurEffects
    val phoneticColor = color
    val debugStroke = Stroke(1f)
}
