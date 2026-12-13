package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import com.mocharealm.accompanist.lyrics.ui.internal.diagnostics.traceLyrics
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedGroup
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedTextUnit
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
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
    val pivot get() = group?.pivot ?: Offset.Zero
    val revealPivot = if (unit == null) position else
        Offset(position.x + unit.width / 2f, position.y - rowTop + unit.text.height / 2f)
    val liftUnit = if (animated && group?.effects?.lift == true) unit ?: group.units.first() else null
    val swellStart = unit?.animationStart ?: 0f
    val swellDuration get() = group?.animationDuration ?: 1f
    val swellAmplitude = if (unit != null && animated && group?.effects?.scale == true) 0.1f * group.intensity else 0f

    fun lift(time: Int) = liftUnit?.lift(time) ?: 0f
    fun scale(time: Int) = if (swellAmplitude == 0f || group == null) 1f
        else 1f + group.swell.transform(glyphProgress(time, swellStart, swellDuration))
}

internal fun glyphProgress(time: Int, start: Float, duration: Float): Float =
    ((time.toDouble() - start) / duration).toFloat().coerceIn(0f, 1f)

internal interface LyricsGlyphBackend {
    fun glyph(scope: DrawScope, quad: GlyphQuad, frame: GlyphFrame)
    fun beforeGlow(scope: DrawScope, quad: GlyphQuad, frame: GlyphFrame) = flush(scope, frame)
    fun flush(scope: DrawScope, frame: GlyphFrame)
}

@OptIn(ExperimentalAtomicApi::class)
internal class GlyphFramePool {
    private val idle = AtomicReference<GlyphFrame?>(null)

    fun acquire(): GlyphFrame = idle.exchange(null) ?: GlyphFrame()

    fun release(frame: GlyphFrame) {
        frame.blend = null
        frame.resetBatch()
        idle.compareAndSet(null, frame)
    }
}

internal class GlyphFrame {
    private val backend = lazy { createGlyphBatch() }
    val batch by backend
    fun resetBatch() {
        if (backend.isInitialized()) batch?.reset()
    }

    val tilePaint by lazy { Paint().apply { filterQuality = FilterQuality.Low } }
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
            with(quad.tile) { draw(opacity, frame.paints, frame.tilePaint) }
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
        val left = pivotX + (quad.pivot.x + (quad.position.x + dx + tile.destination.x - quad.pivot.x) * scale - pivotX) * reveal
        val top = pivotY + (quad.pivot.y + (quad.position.y + lift + tile.destination.y - quad.pivot.y) * scale - pivotY) * reveal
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

internal abstract class GlyphBatch : LyricsGlyphBackend {
    private val pending = arrayOfNulls<GlyphQuad>(128)
    private val buffers = arrayOfNulls<GlyphVertices>(8)
    private val paint by lazy { Paint().apply { filterQuality = FilterQuality.Low } }
    private var count = 0

    abstract fun supports(canvas: Canvas): Boolean

    fun reset() {
        pending.fill(null, 0, count)
        count = 0
        paint.shader = null
    }

    override fun beforeGlow(scope: DrawScope, quad: GlyphQuad, frame: GlyphFrame) {
        if (count == 0) return
        if (frame.blend != null || quad.swellAmplitude != 0f) return flush(scope, frame)
        val left = quad.position.x + quad.tile.destination.x - GlowOutset - 1
        val right = left + quad.tile.dimensions.width + 2 * (GlowOutset + 1)
        for (index in 0 until count) {
            val previous = pending[index]!!
            val start = previous.position.x + previous.tile.destination.x
            if (previous.swellAmplitude != 0f || (start < right && start + previous.tile.dimensions.width > left))
                return flush(scope, frame)
        }
    }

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
            pending.fill(null, 0, count)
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
