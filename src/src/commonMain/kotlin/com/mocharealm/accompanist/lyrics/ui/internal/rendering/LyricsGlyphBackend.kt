package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import com.mocharealm.accompanist.lyrics.ui.internal.diagnostics.traceLyrics
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedGroup
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedTextUnit
import kotlin.math.roundToInt

/** One immutable atlas page, shared by the drawImageRect and textured triangle paths. */
internal class GlyphPage(val image: ImageBitmap) {
    val shader by lazy { createGlyphShader(image) }
}

internal expect fun createGlyphShader(image: ImageBitmap): Shader
internal expect fun createGlyphBatch(): GlyphBatch?

internal class GlyphQuad(
    val tile: TextLayer,
    val position: Offset,
    val slot: Int = -1,
    val group: PreparedGroup? = null,
    unit: PreparedTextUnit? = null,
    rowTop: Float = 0f,
    animated: Boolean = false,
) {
    val pivot = group?.pivot ?: Offset.Zero
    val revealPivot = if (unit == null) position else
        Offset(position.x + unit.width / 2f, position.y - rowTop + unit.text.height / 2f)
    val liftStart = group?.takeIf { animated && it.effects.lift }?.let { unit?.animation?.timing?.start ?: it.sourceStart }
    val liftEnd = if (unit == null) group?.effectsEnd ?: 0f else Float.MAX_VALUE
    val swellStart = unit?.animationStart ?: 0f
    val swellDuration = group?.animationDuration ?: 1f
    val swellAmplitude = if (unit != null && animated && group?.effects?.scale == true) 0.1f * group.intensity else 0f

    fun lift(time: Int) = glyphLift(time, liftStart, liftEnd)
    fun scale(time: Int) = if (swellAmplitude == 0f || group == null) 1f
        else 1f + group.swell.transform(glyphProgress(time, swellStart, swellDuration))
}

internal fun glyphProgress(time: Int, start: Float, duration: Float): Float =
    ((time.toDouble() - start) / duration).toFloat().coerceIn(0f, 1f)

internal fun glyphLift(time: Int, start: Int?, end: Float = Float.MAX_VALUE): Float {
    if (start == null || time >= end) return 0f
    val remaining = 1f - ((time.toDouble() - start) / 700f).toFloat().coerceIn(0f, 1f)
    return 4f * remaining * remaining
}

internal interface LyricsGlyphBackend {
    fun glyph(scope: DrawScope, quad: GlyphQuad, frame: GlyphFrame)
    fun flush(scope: DrawScope, frame: GlyphFrame)
}

internal class GlyphFrame {
    var time = 0
    var origin = 0
    var opacity = 1f
    lateinit var paints: RowPaints
    var blend: UnitBlend? = null
}

internal object CanvasGlyphBackend : LyricsGlyphBackend {
    override fun glyph(scope: DrawScope, quad: GlyphQuad, frame: GlyphFrame) = with(scope) {
        val opacity = frame.opacity * (frame.blend?.alpha(quad.slot) ?: 1f)
        withGlyphTransform(quad, frame) {
            with(quad.tile) { draw(opacity, frame.paints) }
        }
    }

    override fun flush(scope: DrawScope, frame: GlyphFrame) = Unit
}

internal inline fun DrawScope.withGlyphTransform(quad: GlyphQuad, frame: GlyphFrame, block: DrawScope.() -> Unit) =
    withGlyphTransform(
        quad.position, quad.pivot, quad.revealPivot, quad.lift(frame.time), quad.scale(frame.time),
        frame.blend?.dx(quad.slot) ?: 0f, frame.blend?.scale(quad.slot) ?: 1f, block,
    )

internal inline fun DrawScope.withGlyphTransform(
    position: Offset,
    pivot: Offset,
    revealPivot: Offset,
    lift: Float,
    scale: Float,
    dx: Float,
    revealScale: Float,
    block: DrawScope.() -> Unit,
) = withTransform({
    if (revealScale != 1f) scale(revealScale, revealScale, revealPivot + Offset(dx, lift))
    if (scale != 1f) scale(scale, scale, pivot)
    translate(position.x + dx, position.y + lift)
}, block)

internal class GlyphVertices(val capacity: Int) {
    val positions = FloatArray(capacity * 8)
    val texture = FloatArray(capacity * 8)
    val colors = IntArray(capacity * 4)
    val indices = ShortArray(capacity * 6)

    init {
        for (i in 0 until capacity) {
            val vertex = i * 4
            val index = i * 6
            indices[index] = vertex.toShort()
            indices[index + 1] = (vertex + 1).toShort()
            indices[index + 2] = (vertex + 2).toShort()
            indices[index + 3] = (vertex + 2).toShort()
            indices[index + 4] = (vertex + 1).toShort()
            indices[index + 5] = (vertex + 3).toShort()
        }
    }

    fun write(i: Int, quad: GlyphQuad, frame: GlyphFrame) {
        val tile = quad.tile
        val dx = frame.blend?.dx(quad.slot) ?: 0f
        val lift = quad.lift(frame.time)
        val scale = quad.scale(frame.time)
        val reveal = frame.blend?.scale(quad.slot) ?: 1f
        val pivotX = quad.revealPivot.x + dx
        val pivotY = quad.revealPivot.y + lift
        // Canvas applies the reveal transform outside the group transform.
        val left = pivotX + (quad.pivot.x + (quad.position.x + dx - tile.padding - quad.pivot.x) * scale - pivotX) * reveal
        val top = pivotY + (quad.pivot.y + (quad.position.y + lift - tile.padding - quad.pivot.y) * scale - pivotY) * reveal
        val right = left + tile.dimensions.width * scale * reveal
        val bottom = top + tile.dimensions.height * scale * reveal
        writeRect(positions, i * 8, left, top, right, bottom)
        writeRect(texture, i * 8, tile.source.x.toFloat(), tile.source.y.toFloat(),
            (tile.source.x + tile.dimensions.width).toFloat(), (tile.source.y + tile.dimensions.height).toFloat())
        val opacity = frame.blend?.alpha(quad.slot) ?: 1f
        colors.fill(((opacity * 255f).roundToInt() shl 24) or 0x00ffffff, i * 4, i * 4 + 4)
    }

    private fun writeRect(target: FloatArray, i: Int, left: Float, top: Float, right: Float, bottom: Float) {
        target[i] = left
        target[i + 1] = top
        target[i + 2] = right
        target[i + 3] = top
        target[i + 4] = left
        target[i + 5] = bottom
        target[i + 6] = right
        target[i + 7] = bottom
    }
}

/** Batches only consecutive glyphs of a page. A separate draw (such as glow) is a batch boundary. */
internal abstract class GlyphBatch : LyricsGlyphBackend {
    private val pending = arrayOfNulls<GlyphQuad>(128)
    private val buffers = arrayOfNulls<GlyphVertices>(8)
    private val paint by lazy { Paint().apply { filterQuality = FilterQuality.Low } }
    private var count = 0

    abstract fun supports(canvas: Canvas): Boolean

    override fun glyph(scope: DrawScope, quad: GlyphQuad, frame: GlyphFrame) {
        if (!quad.tile.batchable) {
            flush(scope, frame)
            CanvasGlyphBackend.glyph(scope, quad, frame)
            return
        }
        if (count == pending.size || (count > 0 && pending[0]!!.tile.page !== quad.tile.page)) flush(scope, frame)
        pending[count++] = quad
    }

    override fun flush(scope: DrawScope, frame: GlyphFrame) {
        if (count == 0) return
        try {
            val tile = pending[0]!!.tile
            paint.shader = tile.page.shader
            paint.alpha = frame.opacity * if (tile.tintable) frame.paints.glyphAlpha else 1f
            paint.colorFilter = if (tile.tintable) frame.paints.glyphTint else null
            drawBatch(scope.drawContext.canvas, pending, count, frame, paint)
        } finally {
            count = 0
        }
    }

    protected open fun drawBatch(canvas: Canvas, quads: Array<GlyphQuad?>, count: Int, frame: GlyphFrame, paint: Paint) {
        traceLyrics("Lyrics.drawVertices") {
            val bucket = Int.SIZE_BITS - (count - 1).countLeadingZeroBits()
            val buffer = buffers[bucket] ?: GlyphVertices(1 shl bucket).also { buffers[bucket] = it }
            for (i in 0 until count) buffer.write(i, quads[i]!!, frame)
            drawVertices(canvas, buffer, count, frame.blend != null, paint)
        }
    }

    protected abstract fun drawVertices(canvas: Canvas, vertices: GlyphVertices, count: Int, hasVertexColors: Boolean, paint: Paint)
}
