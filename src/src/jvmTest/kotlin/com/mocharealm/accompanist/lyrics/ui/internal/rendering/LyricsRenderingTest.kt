package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import com.mocharealm.accompanist.lyrics.ui.internal.layout.*
import com.mocharealm.accompanist.lyrics.ui.internal.playback.*
import com.mocharealm.accompanist.lyrics.ui.internal.rendering.*
import com.mocharealm.accompanist.lyrics.ui.internal.text.*
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import com.mocharealm.accompanist.lyrics.core.model.SyncedLyrics
import com.mocharealm.accompanist.lyrics.core.model.karaoke.*
import com.mocharealm.accompanist.lyrics.ui.internal.playback.BoundaryCursor
import com.mocharealm.accompanist.lyrics.ui.internal.playback.LyricsPlaybackTimeline
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedLyrics
import com.mocharealm.accompanist.lyrics.ui.preparation.prepareLyrics
import com.mocharealm.accompanist.lyrics.ui.preparation.prepareLyricsLine
import com.mocharealm.accompanist.lyrics.ui.profile.ArabicProfile
import com.mocharealm.accompanist.lyrics.ui.profile.CjkProfile
import com.mocharealm.accompanist.lyrics.ui.profile.FallbackProfile
import com.mocharealm.accompanist.lyrics.ui.profile.DefaultLyricsProfiles
import com.mocharealm.accompanist.lyrics.ui.profile.LatinProfile
import com.mocharealm.accompanist.lyrics.ui.profile.LyricsProfile
import com.mocharealm.accompanist.lyrics.ui.preparation.MeasuredLyricsLine
import com.mocharealm.accompanist.lyrics.ui.profile.ProfileGroupEffects
import com.mocharealm.accompanist.lyrics.ui.profile.ProfileTextUnit
import com.mocharealm.accompanist.lyrics.ui.profile.DefaultLyricsProfile
import com.mocharealm.accompanist.lyrics.ui.internal.rendering.RowPaints
import com.mocharealm.accompanist.lyrics.ui.internal.rendering.LyricsRenderResources
import com.mocharealm.accompanist.lyrics.ui.internal.rendering.RowRenderState
import com.mocharealm.accompanist.lyrics.ui.internal.rendering.drawPreparedRow
import com.mocharealm.accompanist.lyrics.ui.internal.rendering.prepareLineRaster
import kotlin.test.*
import kotlinx.coroutines.*
import com.mocharealm.accompanist.lyrics.ui.internal.test.*

class LyricsRenderingTest {
    @Test
    fun liftUsesScaledFontAndOriginalSyllableDurationAcrossDrawPaths() {
        val density = Density(2f, 1.25f)
        val scaled = TextMeasurer(createFontFamilyResolver(), density, LayoutDirection.Ltr)
        val textStyle = TextStyle(fontSize = 24.sp)
        for (duration in listOf(250, 2400)) {
            val line = prepareLyricsLine(
                source("Sing", 1000, 1000 + duration), DefaultLyricsProfiles, scaled,
                textStyle, textStyle, style, 600f, 2f, true, translationStyle = style,
            )
            val row = line.rows.single()
            val raster = prepareLineRaster(line, Color.White, density, LayoutDirection.Ltr).rows.single()
            val end = 1000 + maxOf(1000, duration)
            assertEquals(end, row.end)
            assertEquals(end, row.windows.last().end)
            for (quad in raster.glyphs + raster.combined.filterNotNull()) {
                assertEquals(3f, quad.lift(999), 0.001f)
                assertEquals(0.75f, quad.lift((1000 + end) / 2), 0.001f)
                assertEquals(0f, quad.lift(end))
            }
        }
    }

    @Test
    fun compactAtlasRetainsInkAndExcludesGlowMargins() {
        val line = prepare(source("Åÿ", 0, 3000))
        val row = line.rows.single()
        val layers = prepareLineRaster(line, Color.White, Density(1f), LayoutDirection.Ltr).rows.single()
        assertTrue(layers.hasGlow)
        val combined = assertNotNull(layers.combined.single())
        assertTrue(combined.tile.dimensions.height < row.height + 4)
        fun render(cached: PreparedRowLayers?): IntArray {
            val image = ImageBitmap(200, 120)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(200f, 120f)) {
                translate(32f, 32f) {
                    drawPreparedRow(row, Int.MAX_VALUE, RowRenderState(row), Color.White,
                        RowPaints(Color.White), false, cached, useBatch = false)
                }
            }
            return IntArray(200 * 120).also { image.readPixels(it) }
        }
        val expected = render(null)
        assertTrue(expected.any { it != 0 })
        assertContentEquals(expected, render(layers))
    }

    @Test
    fun sharedPagesAreChargedOnceAndReleasedAfterLastReference() {
        val first = prepare(source("Same", 0, 300))
        val second = prepare(source("Same", 500, 800))
        val other = prepare(source("Other", 900, 1200))
        val density = Density(1f)
        val direction = LayoutDirection.Ltr
        val budget = prepareLineRaster(first, Color.White, density, direction).pages.sumOf {
            it.width.toLong() * it.height * 4
        }
        val resources = LyricsRenderResources(
            PreparedLyrics(listOf(first, second, other)), Color.White, density, direction, maxCachedBytes = budget,
        )
        val original = resources.raster(first)
        val duplicate = resources.raster(second)
        assertSame(original.pages.single(), duplicate.pages.single())
        assertEquals(budget, resources.cachedBytes)
        assertSame(original, resources.rasterState(first).value)
        resources.retain(other)
        val retained = resources.raster(other)
        assertNull(resources.rasterState(first).value)
        assertNull(resources.rasterState(second).value)
        assertEquals(retained.pages.sumOf { it.width.toLong() * it.height * 4 }, resources.cachedBytes)
        resources.release(other)
        assertTrue(resources.cachedBytes <= budget)
    }

    @Test
    fun queuedVisibleWorkPrecedesPrefetchAndCancellationReleasesPriority() = runBlocking {
        val scheduler = RasterScheduler()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val running = launch {
            scheduler.prefetchRow {
                entered.complete(Unit)
                resume.await()
            }
        }
        entered.await()
        val order = mutableListOf<String>()
        val pending = launch { scheduler.prefetchRow { order.add("prefetch") } }
        yield()
        yield()
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { scheduler.visible { error("cancelled") } }
        cancelled.cancelAndJoin()
        val visible = launch(start = CoroutineStart.UNDISPATCHED) { scheduler.visible { order.add("visible") } }
        resume.complete(Unit)
        withTimeout(5000) { joinAll(running, pending, visible) }
        assertEquals(listOf("visible", "prefetch"), order)
    }

    @Test
    fun onlyDisjointGlowCanPassPendingGlyphs() {
        val line = prepare(source("我", 0, 3000))
        val row = prepareLineRaster(line, Color.White, Density(1f), LayoutDirection.Ltr).rows.single()
        val glyph = row.glyphs.single()
        val far = GlyphQuad(glyph.tile, glyph.position + androidx.compose.ui.geometry.Offset(200f, 0f))
        val counts = mutableListOf<Int>()
        val backend = object : GlyphBatch() {
            override fun supports(canvas: Canvas) = true
            override fun drawVertices(canvas: Canvas, vertices: GlyphVertices, count: Int, hasVertexColors: Boolean, paint: Paint) {
                counts.add(count)
            }
        }
        val frame = GlyphFrame().apply { paints = RowPaints(Color.White) }
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(ImageBitmap(300, 100)), Size(300f, 100f)) {
            backend.glyph(this, glyph, frame)
            backend.beforeGlow(this, far, frame)
            assertTrue(counts.isEmpty())
            backend.glyph(this, far, frame)
            backend.beforeGlow(this, glyph, frame)
            assertEquals(listOf(2), counts)
            backend.glyph(this, glyph, frame)
            backend.reset()
            backend.flush(this, frame)
            assertEquals(listOf(2), counts)
        }
    }

    @Test
    fun vertexWorkspaceIsExclusiveAndReusedAcrossRows() {
        val line = prepare(source("Sing another line"), 110f)
        val resources = LyricsRenderResources(PreparedLyrics(listOf(line)), Color.White, Density(1f), LayoutDirection.Ltr)
        assertTrue(line.rows.size > 1)
        val first = resources.row(line.rows.first()).frames
        val next = resources.row(line.rows.last()).frames
        val frame = first.acquire()
        val nested = next.acquire()
        assertNotSame(frame.batch, nested.batch)
        first.release(frame)
        val reused = next.acquire()
        assertSame(frame.batch, reused.batch)
        next.release(nested)
        next.release(reused)
    }

    @Test
    fun rasterCacheSurvivesConcurrentPreparationAndViewportRelease() = runBlocking {
        val lines = List(40) { prepare(source("cache line $it", 0, 1000)) }
        val resources = LyricsRenderResources(PreparedLyrics(lines), Color.White, Density(1f), LayoutDirection.Ltr)
        coroutineScope {
            repeat(8) { worker ->
                launch(Dispatchers.Default) {
                    repeat(200) { iteration ->
                        val line = lines[(worker * 7 + iteration) % lines.size]
                        resources.retain(line)
                        try {
                            val raster = resources.prepareRaster(line)
                            yield()
                            assertSame(raster, resources.rasterState(line).value,
                                "A retained line must survive another viewport's eviction")
                        } finally {
                            resources.release(line)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun sweepUsesMeasuredCapitalMAndCoversExactLogicalEndpoints() {
        val expectedWidth =
            measurer.measure(
                "M",
                style.copy(textMotion = androidx.compose.ui.text.style.TextMotion.Animated),
                softWrap = false,
            ).size.width.toFloat()
        for (text in listOf("Hello", "生活", "سلام")) {
            val line = prepare(source(text, 1000, 4000), 100f)
            for (row in line.rows) {
                assertEquals(expectedWidth, row.sweepFadeWidth, 0.001f)
                val half = row.sweepFadeWidth / 2f
                val start = RowRenderState(row).sweepCenter(row.sweepStarts.first())
                val end = RowRenderState(row).sweepCenter(row.sweepEnds.last())
                if (row.rtl) {
                    assertEquals(row.sweepRight.first(), start - half, 0.001f)
                    assertEquals(row.sweepLeft.last(), end + half, 0.001f)
                } else {
                    assertEquals(row.sweepLeft.first(), start + half, 0.001f)
                    assertEquals(row.sweepRight.last(), end - half, 0.001f)
                }
            }
        }
    }

    @Test
    fun rowsWithoutEffectsHaveNoLayerStorageRequirements() {
        val line = prepare(source("hello", 0, 300))
        val raster = prepareLineRaster(line, Color.White, Density(1f), LayoutDirection.Ltr)
        for (row in raster.rows) {
            assertFalse(row.hasGlow)
            assertFalse(row.hasPhonetics)
        }
    }

    @Test
    fun singleDrawableGroupsShareTheirCombinedRaster() {
        val line = prepare(source("我", 0, 10000))
        val raster = prepareLineRaster(line, Color.White, Density(1f), LayoutDirection.Ltr)
        for (row in raster.rows) {
            assertSame(row.combined.single(), row.glyphs.single())
        }
    }

    @Test
    fun wholeSourceRangeIsNotClippedWhenMeasuredBoundsUnderestimateTheLayout() {
        val text = "नैन"
        val layout = measurer.measure(text, style, softWrap = false)
        val unit =
            ProfileTextUnit(
                layout = layout,
                left = 0f,
                right = 1f,
                start = 0,
                end = 1,
                sourceRange = TextRange(0, text.length),
            )

        fun render(drawText: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit): ImageBitmap {
            val bitmap = ImageBitmap(240, 80)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(240f, 80f)) {
                drawRect(Color.White)
                drawText()
            }
            return bitmap
        }

        val expected = render { drawText(layout, Color.Black) }
        val actual = render { with(DefaultLyricsProfile()) { draw(unit, Color.Black, Shadow.None) } }
        val expectedPixels = expected.toPixelMap()
        val actualPixels = actual.toPixelMap()
        var inkPixels = 0
        for (y in 0 until expected.height) for (x in 0 until expected.width) {
            assertEquals(expectedPixels[x, y], actualPixels[x, y], "pixel ($x, $y)")
            if (expectedPixels[x, y] != Color.White) inkPixels++
        }
        assertTrue(inkPixels > 0, "The Indic sample must render visible glyphs")
    }

    @Test
    fun rasterCacheSurvivesItemsAndTintChanges() {
        val line = prepare(source("Singing", 0, 10000))
        val prepared = PreparedLyrics(listOf(line))
        val resources = LyricsRenderResources(prepared, Color.White, Density(1f), LayoutDirection.Ltr)
        val raster = resources.raster(line)
        assertSame(raster, resources.raster(line))
        val tint = Color.Red.copy(alpha = 0.5f)
        resources.updateColor(tint)
        assertSame(raster, resources.raster(line))
        val row = line.rows.single()
        val bitmap = ImageBitmap(220, 80)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(220f, 80f)) {
            drawPreparedRow(
                row, Int.MAX_VALUE, resources.row(row), tint, resources.paints, false, raster.rows.single(),
            )
        }
        val pixels = bitmap.toPixelMap()
        val strongest = (0 until bitmap.height).maxOf { y ->
            (0 until bitmap.width).maxOf { x ->
                val pixel = pixels[x, y]
                if (pixel.alpha > 0f) {
                    assertEquals(1f, pixel.red, 0.01f)
                    assertEquals(0f, pixel.green, 0.01f)
                    assertEquals(0f, pixel.blue, 0.01f)
                }
                pixel.alpha
            }
        }
        assertEquals(0.5f, strongest, 0.01f)
        val layers = raster.rows.single()
        val units = layers.glyphs
        assertTrue(units.size > 1)
        assertEquals(1, layers.pageCount)
        for (unit in units) {
            assertTrue(unit.group!!.effects.glow)
            assertSame(units.first().tile.image, unit.tile.image)
        }
        val paints = RowPaints(Color.White)
        assertNotEquals(paints.blurEffects[1], paints.blurEffects[64])
        assertSame(paints.blurEffects[1], resources.paints.blurEffects[1])
    }

    @Test
    fun skiaVerticesMatchCanvasForMultilingualRowsAndSweeps() {
        val line = prepare(source("Singing हिंदी العربية 漢字").copy(
            syllables = listOf(
                KaraokeSyllable("Singing ", 1000, 2600, phonetic = "sing"),
                KaraokeSyllable("हिंदी ", 2600, 2900, phonetic = "hindī"),
                KaraokeSyllable("العربية ", 2900, 3200),
                KaraokeSyllable("漢字", 3200, 3500, phonetic = "かんじ"),
            ), end = 3500,
        ), width = 380f)
        val tint = Color(0.2f, 0.4f, 0.8f, 0.65f)
        val raster = prepareLineRaster(line, tint, Density(1f), LayoutDirection.Ltr)
        val paints = RowPaints(tint)
        fun render(time: Int, useBatch: Boolean): IntArray {
            val bitmap = ImageBitmap(420, 160)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(420f, 160f)) {
                drawRect(Color.White)
                translate(12f, 8f) {
                    for ((i, row) in line.rows.withIndex()) {
                        drawPreparedRow(row, time, RowRenderState(row), tint, paints, false, raster.rows[i],
                            useBatch = useBatch)
                    }
                }
            }
            return IntArray(420 * 160).also { bitmap.readPixels(it) }
        }
        for (time in listOf(600, 1600, 2550, 3100, Int.MAX_VALUE)) {
            val canvas = render(time, false)
            val vertices = render(time, true)
            var ink = 0
            var difference = 0
            for (i in canvas.indices) for (shift in 0..16 step 8) {
                val reference = (canvas[i] shr shift) and 255
                val actual = (vertices[i] shr shift) and 255
                ink += 255 - reference
                difference += kotlin.math.abs(reference - actual)
            }
            assertTrue(ink > 0)
            assertTrue(difference <= 0.025 * ink, "Skia vertices differed from Canvas at $time by ${difference.toDouble() / ink}")
        }
    }

    @Test
    fun rowMaskRendersInactiveActiveAndFinishedWithoutPreparing() {
        val line = prepare(source("Ahhh This is 我的生活 不安です"), 500f)
        val images =
            listOf(0, 1800, 5000).map { time ->
                val bitmap = ImageBitmap(600, 200)
                val canvas = Canvas(bitmap)
                CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, Size(600f, 200f)) {
                    for (row in line.rows) {
                        drawPreparedRow(row, time, RowRenderState(row), Color.White, RowPaints(Color.White), false)
                    }
                }
                bitmap
            }
        fun alphaSum(bitmap: ImageBitmap): Double {
            val pixels = bitmap.toPixelMap()
            var sum = 0.0
            for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) sum +=
                pixels[x, y].alpha
            return sum
        }
        assertTrue(alphaSum(images[0]) > 0)
        assertTrue(alphaSum(images[2]) > alphaSum(images[0]) * 3)
        assertTrue(alphaSum(images[1]) > alphaSum(images[0]))
        assertTrue(alphaSum(images[1]) < alphaSum(images[2]))
        val output = java.io.File("build/reports/rendering").apply { mkdirs() }
        images.forEachIndexed { i, bitmap ->
            java.io
                .File(output, "row-$i.png")
                .writeBytes(
                    bitmap.asSkiaBitmap().let {
                        org.jetbrains.skia.Image.makeFromBitmap(it).encodeToData()!!.bytes
                    }
                )
        }
    }
}
