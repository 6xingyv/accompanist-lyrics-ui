package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.text.drawText
import com.mocharealm.accompanist.lyrics.ui.internal.diagnostics.traceLyrics
import com.mocharealm.accompanist.lyrics.ui.internal.effects.revealAlpha
import com.mocharealm.accompanist.lyrics.ui.internal.effects.revealScale
import com.mocharealm.accompanist.lyrics.ui.preparation.LineVariantBinding
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedRow
import com.mocharealm.accompanist.lyrics.ui.internal.effects.Bounce

/**
 * Per-unit blend between the two geometries of one line. Units that keep their row slide towards
 * their compact x; units whose row changes are painted by both copies with complementary reveal.
 */
internal class UnitBlend(
    internal val binding: LineVariantBinding,
    internal val alignment: Float,
    /** True when this draw paints the aligned geometry of the row. */
    internal val alignedCopy: Boolean,
) {
    private fun reveal(): Float =
        revealAlpha(if (alignedCopy) alignment else 1f - alignment)

    fun visible(unit: Int): Boolean = unit < 0 || alignedCopy || !binding.slides(unit)

    fun reflows(unit: Int) = unit >= 0 && !binding.slides(unit)

    fun alpha(unit: Int): Float = if (reflows(unit)) reveal() else 1f

    fun scale(unit: Int): Float =
        if (reflows(unit)) revealScale(if (alignedCopy) alignment else 1f - alignment) else 1f

    fun dx(unit: Int): Float =
        if (alignedCopy && unit >= 0 && binding.slides(unit)) binding.slideOffset(unit, alignment) else 0f

    fun slideDelta(unit: Int): Float =
        if (alignedCopy && unit >= 0 && binding.slides(unit)) binding.slideOffset(unit, 0f) else 0f
}

internal fun DrawScope.drawPreparedRow(
    row: PreparedRow,
    time: Int,
    state: RowRenderState,
    color: Color,
    paints: RowPaints,
    debug: Boolean,
    layers: PreparedRowLayers? = null,
    glows: RowGlowLayers? = null,
    drawOriginal: Boolean = true,
    drawPhonetics: Boolean = true,
    blend: UnitBlend? = null,
    useBatch: Boolean = true,
) {
    traceLyrics(if (drawOriginal) "Lyrics.drawRow" else "Lyrics.drawPhonetics") {
        val canvas = drawContext.canvas
        val inactive = time < row.start
        val alpha = if (inactive) FocusedRowUnlitAlpha else 1f
        val backend = if (debug || !useBatch) CanvasGlyphBackend else
            layers?.batch?.takeIf { it.supports(canvas) } ?: CanvasGlyphBackend
        val frame = state.glyphFrame.apply {
            this.time = time
            origin = row.start
            opacity = alpha
            this.paints = paints
            this.blend = blend
        }
        val drawColor = if (inactive) color.copy(alpha = color.alpha * alpha) else color
        val phoneticColor =
            if (inactive) paints.phoneticColor.copy(alpha = paints.phoneticColor.alpha * alpha)
            else paints.phoneticColor
        val masked = row.animated && !inactive && time < row.sweepEnd
        if (masked) {
            // Pronunciation has no glow or lift. Its separate reveal only needs a caption-sized
            // sweep layer, rather than another buffer covering the entire original text row.
            val bounds = if (drawOriginal) row.bounds else row.bounds.copy(
                top = row.top + row.height - row.phoneticHeight - 2f,
                bottom = row.top + row.height + 2f,
            )
            canvas.saveLayer(bounds, state.layerPaint)
        }
        try {
            var flat = row.unitStart
            if (drawOriginal) for (runIndex in row.runs.indices) {
                val run = row.runs[runIndex]
                for (groupIndex in run.groups.indices) {
                    val group = run.groups[groupIndex]
                    val groupUnitStart = flat
                    flat += group.units.size
                    val cachedGroup = layers?.runs?.get(runIndex)?.get(groupIndex)
                    val staticText = group.staticText
                    if (
                        !debug &&
                            blend == null &&
                            staticText != null &&
                            (!row.animated ||
                                time < group.sourceStart ||
                                time >= group.effectsEnd ||
                                (!group.awesome && group.commonSource))
                    ) {
                        if (cachedGroup?.combinedGlyph != null) {
                            backend.glyph(this, cachedGroup.combinedGlyph, frame)
                        } else {
                            backend.flush(this, frame)
                            val liftStart = group.sourceStart.takeIf { row.animated && group.effects.lift }
                            val lift = glyphLift(time, liftStart, group.effectsEnd)
                            translate(group.staticPosition.x, group.staticPosition.y + lift) {
                                with(run.profile) { draw(staticText, drawColor, Shadow.None) }
                            }
                        }
                        continue
                    }
                    val groupShadowIndex =
                        if (group.effects.glow && group.effects.glowAsGroup) {
                            val progress =
                                if (!row.animated) 1f
                                else
                                    ((time.toDouble() - group.start) / group.animationDuration).toFloat().coerceIn(0f, 1f)
                            (Bounce.transform(progress).coerceIn(0f, 1f) * 64f).toInt()
                        } else 0
                    for (unitIndex in group.units.indices) {
                        val unit = group.units[unitIndex]
                        val slot = groupUnitStart + unitIndex
                        if (blend != null && !blend.visible(slot)) continue
                        val cached = cachedGroup?.units?.get(unitIndex)
                        val shadowIndex =
                            when {
                                !group.effects.glow || (cached != null && glows == null) -> 0
                                group.effects.glowAsGroup -> groupShadowIndex
                                else -> {
                                    val progress = if (row.animated) glyphProgress(time, unit.animationStart, group.animationDuration)
                                        else 1f
                                    (Bounce.transform(progress).coerceIn(0f, 1f) * 64f).toInt()
                                }
                            }
                        val unitAlpha = blend?.alpha(slot) ?: 1f
                        if (cached != null) {
                            val glow = if (shadowIndex > 0) glows?.glow(runIndex, groupIndex, unitIndex) else null
                            if (glow != null) {
                                backend.flush(this, frame)
                                withGlyphTransform(cached.glyph, frame) {
                                    drawUnitGlow(cached.text, glow, shadowIndex, alpha * unitAlpha, paints)
                                }
                            }
                            backend.glyph(this, cached.glyph, frame)
                            if (debug) withGlyphTransform(cached.glyph, frame) {
                                drawRect(Color.Green, size = Size(unit.width, unit.text.height), style = paints.debugStroke)
                            }
                            continue
                        }
                        backend.flush(this, frame)
                        val liftStart = unit.animation.timing.start.takeIf { row.animated && group.effects.lift }
                        val lift = glyphLift(time, liftStart)
                        val scale = if (row.animated && group.effects.scale)
                            1f + group.swell.transform(glyphProgress(time, unit.animationStart, group.animationDuration))
                        else 1f
                        val unitScale = blend?.scale(slot) ?: 1f
                        val unitDx = blend?.dx(slot) ?: 0f
                        val pivot = Offset(unit.position.x + unit.width / 2f, unit.position.y - row.top + unit.text.height / 2f)
                        withGlyphTransform(unit.position, group.pivot, pivot, lift, scale, unitDx, unitScale) {
                            with(run.profile) {
                                draw(
                                    unit.text,
                                    if (unitAlpha >= 1f) drawColor
                                    else drawColor.copy(alpha = drawColor.alpha * unitAlpha),
                                    if (shadowIndex == 0) Shadow.None
                                    else paints.shadows[shadowIndex],
                                )
                            }
                            if (debug)
                                drawRect(
                                    Color.Green,
                                    size = Size(unit.width, unit.text.height),
                                    style = paints.debugStroke,
                                )
                        }
                    }
                }
            }
            // Phonetics stay anchored below their source group. The row-level sweep mask below
            // still reveals them with playback progress, while text lift/scale effects do not.
            if (drawPhonetics) for (runIndex in row.runs.indices) {
                val run = row.runs[runIndex]
                for (groupIndex in run.groups.indices) {
                    val group = run.groups[groupIndex]
                    val cachedGroup = layers?.runs?.get(runIndex)?.get(groupIndex)
                    for (unitIndex in group.phoneticIndices) {
                        val unit = group.units[unitIndex]
                        val layout = unit.phonetic ?: continue
                        val cached = cachedGroup?.units?.get(unitIndex)?.phonetic
                        if (cached != null) {
                            backend.glyph(this, cached, frame)
                        } else {
                            backend.flush(this, frame)
                            val position = unit.position + unit.phoneticPosition
                            translate(position.x, position.y) { drawText(layout, phoneticColor) }
                        }
                    }
                }
            }
            backend.flush(this, frame)
            if (masked) {
                val center = state.sweepCenter(time)
                // A canvas translation reuses the fixed-width shader on both Android and Skia.
                translate(left = center) {
                    drawRect(
                        state.mask,
                        Offset(row.bounds.left - center, row.bounds.top),
                        row.bounds.size,
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
        } finally {
            if (masked) canvas.restore()
        }
    }
}
