package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import android.annotation.TargetApi
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.media.ImageReader
import android.os.Build
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.test.platform.app.InstrumentationRegistry
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeAlignment
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeSyllable
import com.mocharealm.accompanist.lyrics.ui.preparation.LineVariantBinding
import com.mocharealm.accompanist.lyrics.ui.preparation.prepareLyricsLine
import com.mocharealm.accompanist.lyrics.ui.profile.DefaultLyricsProfiles
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LyricsGlyphBackendDeviceTest {
    private val density = Density(1f)
    private val direction = LayoutDirection.Ltr
    private val width = 320
    private val height = 112
    private val tint = Color(0.8f, 0.2f, 0.4f, 0.8f)

    private fun sample() = prepareLyricsLine(
        KaraokeLine.MainKaraokeLine(
            listOf(
                KaraokeSyllable("Singing ", 1000, 3500, phonetic = "sing"),
                KaraokeSyllable("आज ", 3500, 3800),
                KaraokeSyllable("سلام", 3800, 4200),
            ),
            null, KaraokeAlignment.Start, 1000, 4200,
        ),
        DefaultLyricsProfiles,
        TextMeasurer(createFontFamilyResolver(InstrumentationRegistry.getInstrumentation().targetContext), density, direction),
        TextStyle(fontSize = 26.sp),
        TextStyle(fontSize = 18.sp),
        TextStyle(fontSize = 12.sp),
        288f, 1f, true,
        translationStyle = TextStyle.Default,
    )

    @Test
    fun softwareCanvasMatchesTheExplicitCanvasPath() {
        val line = sample()
        val raster = prepareLineRaster(line, tint, density, direction)
        val paints = RowPaints(tint)
        fun render(useBatch: Boolean): List<Int> {
            val bitmap = ImageBitmap(width, height)
            CanvasDrawScope().draw(density, direction, Canvas(bitmap), Size(width.toFloat(), height.toFloat())) {
                for ((i, row) in line.rows.withIndex()) {
                    drawPreparedRow(row, 1800, RowRenderState(row), tint, paints, false,
                        raster.rows[i], useBatch = useBatch)
                }
            }
            return IntArray(width * height).also { bitmap.readPixels(it) }.toList()
        }
        val expected = render(false)
        assertTrue(expected.any { it != 0 })
        assertEquals(expected, render(true))
    }

    @Test
    @TargetApi(29)
    fun hardwareVerticesAndMeshFollowCanvasAcrossPlaybackAndReflow() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val line = sample()
        val raster = prepareLineRaster(line, tint, density, direction)
        val glyphs = raster.rows.flatMap { row -> row.runs.flatMap { run -> run.flatMap { group ->
            group.units.flatMap { listOfNotNull(it.glyph, it.phonetic) }
        } } }
        assertTrue(glyphs.any { it.swellAmplitude > 0f && it.liftStart != null })
        val paints = RowPaints(tint)
        val count = glyphs.maxOf { it.slot } + 1
        val binding = LineVariantBinding(FloatArray(count) { 9f }, BooleanArray(count) { it % 2 == 0 })
        val vertices = checkNotNull(createGlyphBatch())
        assertEquals(AndroidVerticesGlyphBatch::class, vertices::class)
        val mesh = if (Build.VERSION.SDK_INT >= 34) AndroidMeshGlyphBatch() else null

        fun render(backend: LyricsGlyphBackend, time: Int, alignment: Float?): IntArray =
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).use { reader ->
                val node = RenderNode("LyricsBackendTest").apply { setPosition(0, 0, width, height) }
                val renderer = HardwareRenderer()
                try {
                    renderer.setSurface(reader.surface)
                    renderer.setContentRoot(node)
                    val recording = node.beginRecording()
                    val canvas = Canvas(recording)
                    if (backend is GlyphBatch) assertTrue(backend.supports(canvas))
                    try {
                        CanvasDrawScope().draw(density, direction, canvas, Size(width.toFloat(), height.toFloat())) {
                            drawRect(Color.White)
                            val frame = GlyphFrame().apply {
                                this.time = time
                                origin = line.source.start
                                opacity = 0.65f
                                this.paints = paints
                                blend = alignment?.let { UnitBlend(binding, it, alignedCopy = true) }
                            }
                            translate(4f, 8f) {
                                for (glyph in glyphs) backend.glyph(this, glyph, frame)
                                backend.flush(this, frame)
                            }
                        }
                    } finally {
                        node.endRecording()
                    }
                    repeat(4) {
                        val status = renderer.createRenderRequest().setVsyncTime(System.nanoTime())
                            .setWaitForPresent(true).syncAndDraw()
                        if (status and HardwareRenderer.SYNC_FRAME_DROPPED == 0) return@use readFrame(reader)
                        Thread.sleep(20)
                    }
                    error("HardwareRenderer dropped all frame requests")
                } finally {
                    renderer.destroy()
                }
            }
        for ((time, blend) in listOf(970 to null, 1340 to null, 1900 to 0.25f, 2300 to 0.73f, 4300 to null)) {
            val expected = render(CanvasGlyphBackend, time, blend)
            assertPixels(expected, render(vertices, time, blend), "Default Vertices at $time")
            if (mesh != null) assertPixels(expected, render(mesh, time, blend), "Mesh at $time")
        }
        if (mesh != null) assertTrue(mesh.meshAvailable, "Native Mesh did not draw")
    }

    private fun readFrame(reader: ImageReader): IntArray {
        repeat(100) {
            reader.acquireLatestImage()?.use { image ->
                val plane = image.planes.single()
                val bytes = plane.buffer
                return IntArray(width * height * 3) { i ->
                    val pixel = i / 3
                    bytes.get((pixel / width) * plane.rowStride + (pixel % width) * plane.pixelStride + i % 3)
                        .toInt() and 255
                }
            }
            Thread.sleep(10)
        }
        error("HardwareRenderer returned no frame")
    }

    private fun assertPixels(expected: IntArray, actual: IntArray, label: String) {
        val ink = expected.sumOf { 255 - it }
        assertTrue(ink > 0, "Canvas must paint visible ink")
        val difference = expected.indices.sumOf { abs(expected[it] - actual[it]) }
        assertTrue(difference.toDouble() / ink <= 0.025, "$label differed by ${difference.toDouble() / ink}")
    }
}
