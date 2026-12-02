package com.mocharealm.accompanist.lyrics.ui.internal.effects

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mocharealm.accompanist.lyrics.ui.composable.lyrics.LyricsFade

internal fun Modifier.lyricsViewportEffects(
    top: LyricsFade,
    bottom: LyricsFade,
    anchor: Dp,
    blendMode: BlendMode,
): Modifier {
    val hasFade = top.hasLength(anchor) || bottom.hasLength(anchor)
    if (!hasFade && blendMode == BlendMode.SrcOver) return this

    val layer = graphicsLayer {
        compositingStrategy = CompositingStrategy.Offscreen
        this.blendMode = blendMode
    }
    return if (hasFade) layer.lyricsEdgeFade(top, bottom, anchor) else layer
}

private fun LyricsFade.hasLength(anchor: Dp) = when (this) {
    is LyricsFade.Fixed -> length > 0.dp
    is LyricsFade.Fraction -> fraction > 0f
    is LyricsFade.ToAnchor -> anchor > inset
}

/** Apply inside an offscreen layer so the masks affect only the lyrics. */
internal fun Modifier.lyricsEdgeFade(top: LyricsFade, bottom: LyricsFade, anchor: Dp) =
    drawWithCache {
        fun LyricsFade.length(): Float = when (this) {
            is LyricsFade.Fixed -> length.toPx()
            is LyricsFade.Fraction -> size.height * fraction
            is LyricsFade.ToAnchor -> (anchor - inset).toPx()
        }.coerceIn(0f, size.height)

        val topLength = top.length()
        val bottomLength = bottom.length()
        val height = size.height
        if (topLength > 0f && bottomLength > 0f && topLength + bottomLength <= height) {
            val mask = Brush.verticalGradient(
                0f to Color.Transparent,
                topLength / height to Color.Black,
                (height - bottomLength) / height to Color.Black,
                1f to Color.Transparent,
                endY = height,
            )
            return@drawWithCache onDrawWithContent {
                drawContent()
                drawRect(mask, blendMode = BlendMode.DstIn)
            }
        }
        // Overlapping ramps multiply their alpha in the shared area.
        val topBrush = if (topLength > 0f) Brush.verticalGradient(
            listOf(Color.Transparent, Color.Black), startY = 0f, endY = topLength,
        ) else null
        val bottomBrush = if (bottomLength > 0f) Brush.verticalGradient(
            listOf(Color.Black, Color.Transparent),
            startY = size.height - bottomLength, endY = size.height,
        ) else null
        onDrawWithContent {
            drawContent()
            topBrush?.let { drawRect(it, blendMode = BlendMode.DstIn) }
            bottomBrush?.let { drawRect(it, blendMode = BlendMode.DstIn) }
        }
    }
