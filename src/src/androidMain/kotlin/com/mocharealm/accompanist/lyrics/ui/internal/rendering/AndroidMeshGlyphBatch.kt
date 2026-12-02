package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import android.annotation.TargetApi
import android.graphics.BlendMode
import android.graphics.Mesh
import android.graphics.MeshSpecification
import android.graphics.RectF
import android.util.Log
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.nativePaint
import com.mocharealm.accompanist.lyrics.ui.internal.diagnostics.traceLyrics
import com.mocharealm.accompanist.lyrics.ui.preparation.LineVariantBinding
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

@TargetApi(34)
internal class AndroidMeshGlyphBatch : AndroidVerticesGlyphBatch() {
    private class Batch(
        val quads: Array<GlyphQuad?>,
        val binding: LineVariantBinding?,
        val aligned: Boolean,
        val mesh: Mesh,
    ) {
        private var previousTime = Float.NaN
        private var previousAlignment = Float.NaN
        private var previousReveal = Float.NaN

        fun matches(tiles: Array<GlyphQuad?>, count: Int, blend: UnitBlend?) =
            quads.size == count && binding === blend?.binding && aligned == (blend?.alignedCopy ?: false) &&
                quads.indices.all { quads[it] === tiles[it] }

        fun update(frame: GlyphFrame) {
            val time = (frame.time.toLong() - frame.origin).toFloat()
            val alignment = frame.blend?.alignment ?: 1f
            val reveal = if (frame.blend?.alignedCopy == false) 1f - alignment else alignment
            if (time == previousTime && alignment == previousAlignment && reveal == previousReveal) return
            mesh.setFloatUniform("lyricsFrame", time, alignment, reveal, 0f)
            previousTime = time
            previousAlignment = alignment
            previousReveal = reveal
        }
    }

    // Glow can split a row into many single-glyph draws at once. Keep their meshes independently
    // of the small cache for ranges whose boundaries change during playback.
    private val singleGlyphMeshes = mutableMapOf<GlyphQuad, Batch>()
    private val ranges = ArrayList<Batch>(16)
    internal var meshAvailable = true
        private set

    override fun drawBatch(canvas: Canvas, quads: Array<GlyphQuad?>, count: Int, frame: GlyphFrame, paint: Paint) {
        if (meshAvailable) {
            try {
                val spec = specification
                if (spec != null) {
                    traceLyrics("Lyrics.drawMesh") {
                        val batch = if (count == 1) {
                            val glyph = quads[0]!!
                            singleGlyphMeshes[glyph]?.takeIf { it.matches(quads, count, frame.blend) }
                                ?: createBatch(spec, quads, count, frame).also { singleGlyphMeshes[glyph] = it }
                        } else {
                            val index = ranges.indexOfFirst { it.matches(quads, count, frame.blend) }
                            val range = if (index >= 0) ranges.removeAt(index) else createBatch(spec, quads, count, frame)
                            if (ranges.size == 16) ranges.removeAt(0)
                            ranges.add(range)
                            range
                        }
                        batch.update(frame)
                        canvas.nativeCanvas.drawMesh(batch.mesh, BlendMode.MODULATE, paint.nativePaint)
                    }
                    return
                }
            } catch (unsupported: IllegalArgumentException) {
                Log.w("LyricsRenderer", "Mesh rejected; using drawVertices", unsupported)
                singleGlyphMeshes.clear()
                ranges.clear()
            }
            meshAvailable = false
        }
        super.drawBatch(canvas, quads, count, frame, paint)
    }

    private fun createBatch(spec: MeshSpecification, quads: Array<GlyphQuad?>, count: Int, frame: GlyphFrame): Batch {
        val vertices = ByteBuffer.allocateDirect(count * 4 * STRIDE).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val indices = ByteBuffer.allocateDirect(count * 6 * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        val bounds = RectF()
        for (i in 0 until count) {
            val quad = quads[i]!!
            val tile = quad.tile
            val left = quad.position.x - tile.padding
            val top = quad.position.y - tile.padding
            val right = left + tile.dimensions.width
            val bottom = top + tile.dimensions.height
            val slide = frame.blend?.slideDelta(quad.slot) ?: 0f
            val reflow = if (frame.blend?.reflows(quad.slot) == true) 1f else 0f
            val liftStart = quad.liftStart
            val maxLift = if (liftStart == null) 0f else 4f
            // Bound every phase of the lift, swell and phonetic reveal for native culling.
            val dx = abs(slide)
            val xMargin = dx + (max(abs(left - quad.pivot.x), abs(right - quad.pivot.x)) + dx) * quad.swellAmplitude
            val yMargin = maxLift + (max(abs(top - quad.pivot.y), abs(bottom - quad.pivot.y)) + maxLift) * quad.swellAmplitude
            val minX = minOf(left - xMargin, quad.revealPivot.x - dx)
            val maxX = maxOf(right + xMargin, quad.revealPivot.x + dx)
            val minY = minOf(top - yMargin, quad.revealPivot.y)
            val maxY = maxOf(bottom + yMargin, quad.revealPivot.y + maxLift)
            if (i == 0) bounds.set(minX, minY, maxX, maxY) else bounds.union(minX, minY, maxX, maxY)
            for (corner in 0..3) {
                val rightSide = corner and 1 != 0
                val bottomSide = corner and 2 != 0
                vertices.put(if (rightSide) right else left)
                vertices.put(if (bottomSide) bottom else top)
                vertices.put((tile.source.x + if (rightSide) tile.dimensions.width else 0).toFloat())
                vertices.put((tile.source.y + if (bottomSide) tile.dimensions.height else 0).toFloat())
                vertices.put(quad.pivot.x)
                vertices.put(quad.pivot.y)
                vertices.put(quad.revealPivot.x)
                vertices.put(quad.revealPivot.y)
                vertices.put(if (liftStart == null) 0f else (liftStart.toLong() - frame.origin).toFloat())
                vertices.put((quad.liftEnd.toDouble() - frame.origin).toFloat())
                vertices.put((quad.swellStart.toDouble() - frame.origin).toFloat())
                vertices.put(quad.swellDuration)
                vertices.put(maxLift)
                vertices.put(quad.swellAmplitude)
                vertices.put(slide)
                vertices.put(reflow)
            }
            val vertex = i * 4
            indices.put(vertex.toShort()).put((vertex + 1).toShort()).put((vertex + 2).toShort())
            indices.put((vertex + 2).toShort()).put((vertex + 1).toShort()).put((vertex + 3).toShort())
        }
        vertices.rewind()
        indices.rewind()
        val mesh = Mesh(spec, Mesh.TRIANGLES, vertices, count * 4, indices, bounds)
        return Batch(quads.copyOf(count), frame.blend?.binding, frame.blend?.alignedCopy ?: false, mesh)
    }

    private companion object {
        const val STRIDE = 64
        val specification by lazy {
            try {
                val float4 = MeshSpecification.TYPE_FLOAT4
                MeshSpecification.make(
                    arrayOf(
                        MeshSpecification.Attribute(float4, 0, "corner"),
                        MeshSpecification.Attribute(float4, 16, "pivots"),
                        MeshSpecification.Attribute(float4, 32, "timing"),
                        MeshSpecification.Attribute(float4, 48, "motion"),
                    ),
                    STRIDE,
                    arrayOf(
                        MeshSpecification.Varying(MeshSpecification.TYPE_FLOAT2, "uv"),
                        MeshSpecification.Varying(MeshSpecification.TYPE_FLOAT, "opacity"),
                    ),
                    VERTEX_SHADER,
                    FRAGMENT_SHADER,
                )
            } catch (unsupported: IllegalArgumentException) {
                Log.w("LyricsRenderer", "Mesh shader unavailable; using drawVertices", unsupported)
                null
            }
        }

        const val VERTEX_SHADER = """
            uniform float4 lyricsFrame;

            Varyings main(const Attributes attributes) {
                float time = lyricsFrame.x;
                float4 timing = attributes.timing;
                float4 motion = attributes.motion;
                float remaining = 1.0 - clamp((time - timing.x) / 700.0, 0.0, 1.0);
                float lift = time < timing.y ? motion.x * remaining * remaining : 0.0;
                float p = clamp((time - timing.z) / timing.w, 0.0, 1.0);
                float swell = 1.0 + 4.0 * motion.y * p * (1.0 - p);
                float2 shift = float2(motion.z * (1.0 - lyricsFrame.y), lift);
                float reveal = clamp(lyricsFrame.z, 0.0, 1.0);
                float scale = motion.w > 0.0 ? 0.8 + 0.2 * reveal : 1.0;

                Varyings varyings;
                float2 point = attributes.corner.xy + shift;
                float2 groupPivot = attributes.pivots.xy;
                point = groupPivot + (point - groupPivot) * swell;
                float2 revealPivot = attributes.pivots.zw + shift;
                varyings.position = revealPivot + (point - revealPivot) * scale;
                varyings.uv = attributes.corner.zw;
                varyings.opacity = motion.w > 0.0 ? clamp(reveal / 0.65, 0.0, 1.0) : 1.0;
                return varyings;
            }
        """

        const val FRAGMENT_SHADER = """
            float2 main(const Varyings varyings, out half4 color) {
                color = half4(half(varyings.opacity));
                return varyings.uv;
            }
        """
    }
}
