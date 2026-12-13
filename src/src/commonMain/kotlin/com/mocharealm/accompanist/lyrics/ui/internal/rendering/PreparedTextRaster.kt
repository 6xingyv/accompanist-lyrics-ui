package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.text.TextLayoutInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.mocharealm.accompanist.lyrics.ui.internal.diagnostics.traceLyrics
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedLine
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedRow
import com.mocharealm.accompanist.lyrics.ui.profile.DefaultLyricsProfiles
import com.mocharealm.accompanist.lyrics.ui.profile.LyricsProfile
import com.mocharealm.accompanist.lyrics.ui.profile.ProfileTextUnit
import kotlin.math.ceil

internal const val GlowOutset = 32

/** Fixed-origin raster tiles are prepared off the UI thread as lines enter the working set. */
internal class PreparedRowLayers(
    density: Density,
    layoutDirection: LayoutDirection,
    row: PreparedRow,
    color: Color,
    tileCache: RasterTiles = RasterTiles(),
) {
    private val unitCount = row.runs.sumOf { run -> run.groups.sumOf { it.units.size } }
    val glyphs = ArrayList<GlyphQuad>(unitCount)
    val combined = arrayOfNulls<GlyphQuad>(row.runs.sumOf { it.groups.size })
    val hasGlow = row.runs.any { run -> run.groups.any { it.effects.glow } }
    val hasPhonetics = row.runs.any { run -> run.groups.any { it.phoneticIndices.isNotEmpty() } }
    val phonetics = if (hasPhonetics) arrayOfNulls<GlyphQuad>(unitCount) else null
    internal val pageCount: Int
    internal val hasBakedColor: Boolean

    init {
        val masks = TextAtlas(density, layoutDirection, tileCache, tintable = true)
        var colored: TextAtlas? = null
        val maskLayouts = mutableMapOf<TextLayoutInput, Boolean>()

        fun coloredAtlas(): TextAtlas = colored ?: TextAtlas(
            density, layoutDirection, tileCache, tintable = false,
        ).also { colored = it }

        fun atlas(layout: TextLayoutResult): TextAtlas =
            if (color != Color.Unspecified &&
                maskLayouts.getOrPut(layout.layoutInput) { layout.layoutInput.canUseGlyphMask() }
            ) masks else coloredAtlas()

        var slot = row.unitStart
        var groupIndex = 0
        for (run in row.runs) {
            val builtin = DefaultLyricsProfiles.any { it === run.profile }
            fun text(unit: ProfileTextUnit): TextLayer {
                val target = if (builtin) atlas(unit.layout) else coloredAtlas()
                return target.text(run.profile, unit, color, cacheable = builtin)
            }
            for (group in run.groups) {
                val staticTile = group.staticText?.let { text(it) }
                for (unit in group.units) {
                    val tile = if (unit.text === group.staticText && staticTile != null) staticTile
                        else text(unit.text)
                    unit.phonetic?.let { layout ->
                        phonetics!![glyphs.size] =
                            GlyphQuad(atlas(layout).phonetic(layout, color), unit.position + unit.phoneticPosition)
                    }
                    glyphs.add(GlyphQuad(tile, unit.position, slot++, group, unit, row.top, row.animated))
                }
                if (staticTile != null) {
                    val last = glyphs.last()
                    combined[groupIndex] =
                        if (group.units.size == 1 && last.tile === staticTile && last.position == group.staticPosition) last
                        else GlyphQuad(staticTile, group.staticPosition, group = group, animated = row.animated)
                }
                groupIndex++
            }
        }
        masks.finish()
        colored?.finish()
        pageCount = masks.pageCount + (colored?.pageCount ?: 0)
        hasBakedColor = colored != null
    }

    fun collectPages(pages: MutableSet<ImageBitmap>) {
        for (quad in combined) if (quad != null) pages.add(quad.tile.image)
        for (quad in glyphs) pages.add(quad.tile.image)
        if (phonetics != null) for (quad in phonetics) if (quad != null) pages.add(quad.tile.image)
    }
}

/**
 * Only records references to already-rasterized pixels; never calls profiles or rasterizes text.
 * Layers are allocated on first animated use, rather than for every unit as a row enters the cache.
 */
internal class RowGlowLayers(
    private val scope: CacheDrawScope,
    private val raster: PreparedRowLayers,
) {
    private val glowLayers = arrayOfNulls<GraphicsLayer>(raster.glyphs.size)
    fun glow(index: Int): GraphicsLayer =
        glowLayers[index] ?: createLayer(raster.glyphs[index].tile).also { glowLayers[index] = it }

    private fun createLayer(tile: TextLayer): GraphicsLayer =
        scope.obtainGraphicsLayer().apply {
            compositingStrategy = CompositingStrategy.Offscreen
            val size = IntSize(tile.dimensions.width + GlowOutset * 2, tile.dimensions.height + GlowOutset * 2)
            record(scope, scope.layoutDirection, size) {
                drawImage(tile.image, tile.source, tile.dimensions, IntOffset(GlowOutset, GlowOutset), tile.dimensions)
            }
        }
}

internal fun DrawScope.drawUnitGlow(
    tile: TextLayer,
    glow: GraphicsLayer,
    shadowIndex: Int,
    opacity: Float,
    paints: RowPaints,
) {
    glow.renderEffect = paints.blurEffects[shadowIndex]
    if (tile.tintable) glow.colorFilter = paints.glyphTint
    val alpha = if (tile.tintable) opacity * paints.glyphAlpha else opacity
    glow.alpha = alpha * 0.4f * shadowIndex / 64f
    translate((tile.destination.x - GlowOutset).toFloat(), (tile.destination.y - GlowOutset).toFloat()) {
        drawLayer(glow)
    }
}

internal class TextLayer(
    val tintable: Boolean,
    val batchable: Boolean,
) {
    var source = IntOffset.Zero
    var dimensions = IntSize.Zero
    var destination = IntOffset.Zero
    lateinit var page: GlyphPage
    val image get() = page.image

    fun DrawScope.draw(alpha: Float, paints: RowPaints, paint: Paint) {
        paint.alpha = if (tintable) alpha * paints.glyphAlpha else alpha
        paint.colorFilter = if (tintable) paints.glyphTint else null
        drawContext.canvas.drawImageRect(image, source, dimensions, destination, dimensions, paint)
    }
}

internal class RasterTiles(private val lookup: ((Any) -> TextLayer?)? = null) {
    val entries = mutableMapOf<Any, TextLayer>()

    fun getOrPut(key: Any, create: () -> TextLayer): TextLayer =
        entries.getOrPut(key) { lookup?.invoke(key) ?: create() }
}

internal class DisplayUnitRasterCache {
    private class PageEntry(val bytes: Long) {
        val keys = mutableSetOf<Any>()
        var references = 0
    }

    private val tiles = mutableMapOf<Any, TextLayer>()
    private val pages = mutableMapOf<ImageBitmap, PageEntry>()
    private val idle = linkedSetOf<ImageBitmap>()
    var bytes = 0L
        private set

    fun get(key: Any): TextLayer? {
        val tile = tiles[key] ?: return null
        return traceLyrics("Lyrics.displayUnitCacheHit") { tile }
    }

    fun retain(raster: PreparedLineRaster, prepared: RasterTiles) {
        for (page in raster.pages) {
            val entry = pages.getOrPut(page) {
                PageEntry(page.width.toLong() * page.height * 4L).also { bytes += it.bytes }
            }
            if (entry.references++ == 0) idle.remove(page)
        }
        for ((key, tile) in prepared.entries) {
            if (key !in tiles) {
                tiles[key] = tile
                pages.getValue(tile.image).keys.add(key)
            }
        }
    }

    fun release(raster: PreparedLineRaster) {
        for (page in raster.pages) {
            val entry = pages.getValue(page)
            if (--entry.references == 0) {
                if (entry.keys.isEmpty()) remove(page) else idle.add(page)
            }
        }
    }

    fun trimUnused(maxBytes: Long) {
        while (bytes > maxBytes && idle.isNotEmpty()) remove(idle.first())
    }

    private fun remove(page: ImageBitmap) {
        idle.remove(page)
        val entry = pages.remove(page) ?: return
        bytes -= entry.bytes
        for (key in entry.keys) tiles.remove(key)
    }
}

private data class DefaultTextRasterKey(
    val profile: LyricsProfile,
    val layout: TextLayoutInput,
    val left: Float,
    val right: Float,
    val sourceRange: TextRange?,
    val bakedColor: Color?,
)

private data class PhoneticRasterKey(val layout: TextLayoutInput, val bakedColor: Color?)

/** Rich styles and potential color glyphs keep their original raster colors. */
private fun TextLayoutInput.canUseGlyphMask(): Boolean =
    text.spanStyles.isEmpty() && style.brush == null &&
        (style.background == Color.Unspecified || style.background.alpha == 0f) &&
        (style.shadow == null || style.shadow == Shadow.None) &&
        text.text.none {
            it.isSurrogate() || it.category == CharCategory.OTHER_SYMBOL ||
                it.category == CharCategory.PRIVATE_USE || it == '\uFE0F' || it == '\u20E3'
        }

/** Shelf packing is performed once during raster preparation, with bounded page dimensions. */
private class TextAtlas(
    private val density: Density,
    private val layoutDirection: LayoutDirection,
    private val tileCache: RasterTiles,
    private val tintable: Boolean,
) {
    private class Entry(
        val tile: TextLayer,
        val origin: IntOffset,
        val size: IntSize,
        val padding: Int,
        val draw: DrawScope.() -> Unit,
    ) {
        fun crop(pixels: IntArray, stride: Int) {
            var left = size.width
            var top = size.height
            var right = -1
            var bottom = -1
            for (row in 0 until size.height) {
                val start = (origin.y + row) * stride + origin.x
                var first = 0
                while (first < size.width && pixels[start + first] ushr 24 == 0) first++
                if (first == size.width) continue
                var last = size.width - 1
                while (last > first && pixels[start + last] ushr 24 == 0) last--
                left = minOf(left, first)
                right = maxOf(right, last)
                top = minOf(top, row)
                bottom = row
            }
            if (right < left) {
                tile.dimensions = IntSize(1, 1)
            } else {
                tile.destination = IntOffset(left - padding - 1, top - padding - 1)
                tile.dimensions = IntSize(right - left + 3, bottom - top + 3)
            }
        }
    }

    private val entries = mutableListOf<Entry>()
    // Linear sampling of a triangle can reach half a texel beyond the tile at its edges.
    private var x = 1
    private var y = 1
    private var shelfHeight = 0
    private var width = 0
    var pageCount = 0
        private set

    fun text(
        profile: LyricsProfile,
        text: ProfileTextUnit,
        color: Color,
        cacheable: Boolean,
    ): TextLayer {
        val bakedColor = color.takeUnless { tintable }
        val drawColor = bakedColor ?: Color.White
        val height = ceil(text.height).toInt()
        val padding = maxOf(2, (height + 1) / 2)
        if (!cacheable) return add(text.width, height, maxOf(32, padding)) {
            with(profile) { draw(text, drawColor, Shadow.None) }
        }
        val key = DefaultTextRasterKey(
            profile, text.layout.layoutInput, text.left, text.right, text.sourceRange, bakedColor,
        )
        val range = text.sourceRange
        val width = if (range?.min == 0 && range.max == text.layout.layoutInput.text.length)
            maxOf(text.width, text.layout.size.width.toFloat()) else text.width
        return cached(key, width, height, padding) {
            with(profile) { draw(text, drawColor, Shadow.None) }
        }
    }

    fun phonetic(layout: TextLayoutResult, color: Color): TextLayer {
        val bakedColor = color.takeUnless { tintable }
        return cached(
            PhoneticRasterKey(layout.layoutInput, bakedColor), layout.size.width.toFloat(),
            layout.size.height, maxOf(2, layout.size.height / 2),
        ) {
            drawText(layout, bakedColor ?: Color.White)
        }
    }

    private fun cached(
        key: Any,
        textWidth: Float,
        height: Int,
        padding: Int,
        draw: DrawScope.() -> Unit,
    ): TextLayer {
        return tileCache.getOrPut(key) { add(textWidth, height, padding, true, draw) }
    }

    private fun add(
        textWidth: Float,
        height: Int,
        padding: Int,
        batchable: Boolean = false,
        draw: DrawScope.() -> Unit,
    ): TextLayer {
        val size =
            IntSize(
                ceil(textWidth).toInt().coerceAtLeast(1) + 2 * padding,
                height.coerceAtLeast(1) + 2 * padding,
            )
        if (x > 1 && x + size.width + 1 > 2048) {
            y += shelfHeight
            x = 1
            shelfHeight = 0
        }
        if (y + size.height + 1 > 2048 && entries.isNotEmpty()) finish()
        val tile = TextLayer(tintable, batchable)
        entries.add(Entry(tile, IntOffset(x, y), size, padding, draw))
        x += size.width + 2
        width = maxOf(width, x)
        shelfHeight = maxOf(shelfHeight, size.height + 2)
        return tile
    }

    fun finish() {
        if (entries.isEmpty()) return
        val scratch = ImageBitmap(width, y + shelfHeight)
        CanvasDrawScope().draw(
            density,
            layoutDirection,
            Canvas(scratch),
            Size(width.toFloat(), (y + shelfHeight).toFloat()),
        ) {
            for (entry in entries) {
                clipRect(
                    entry.origin.x.toFloat(),
                    entry.origin.y.toFloat(),
                    (entry.origin.x + entry.size.width).toFloat(),
                    (entry.origin.y + entry.size.height).toFloat(),
                ) {
                    translate(
                        (entry.origin.x + entry.padding).toFloat(),
                        (entry.origin.y + entry.padding).toFloat(),
                        entry.draw,
                    )
                }
            }
        }
        val pixels = IntArray(scratch.width * scratch.height)
        scratch.readPixels(pixels)
        var packedWidth = 0
        var packedHeight = 0
        var packedX = 0
        var packedY = 0
        var shelf = 1
        for (entry in entries) {
            entry.crop(pixels, scratch.width)
            val tile = entry.tile
            if (entry.origin.y != shelf) {
                shelf = entry.origin.y
                packedX = 0
                packedY = packedHeight
            }
            tile.source = IntOffset(packedX, packedY)
            packedX += tile.dimensions.width
            packedWidth = maxOf(packedWidth, packedX)
            packedHeight = maxOf(packedHeight, packedY + tile.dimensions.height)
        }
        val page = GlyphPage(ImageBitmap(packedWidth, packedHeight))
        val canvas = Canvas(page.image)
        val copy = Paint().apply { filterQuality = FilterQuality.None }
        for (entry in entries) {
            val tile = entry.tile
            tile.page = page
            val source = entry.origin + IntOffset(entry.padding, entry.padding) + tile.destination
            canvas.drawImageRect(scratch, source, tile.dimensions, tile.source, tile.dimensions, copy)
        }
        // Upload near the viewport, not while rasterizing every line in the song.
        // Warming the entire song here evicts useful textures before they are drawn.
        pageCount++
        entries.clear()
        x = 1
        y = 1
        shelfHeight = 0
        width = 0
    }
}

internal class PreparedLineRaster(
    val rows: List<PreparedRowLayers>,
    color: Color,
) {
    val bakedColor = color.takeIf { it == Color.Unspecified || rows.any { row -> row.hasBakedColor } }
    val pages = buildSet { for (row in rows) row.collectPages(this) }.toList()

    fun matches(color: Color): Boolean =
        bakedColor == color || (bakedColor == null && color != Color.Unspecified)
}

/** Caller prepares off the UI thread and publishes the complete line only after all pages exist. */
internal fun prepareLineRaster(
    line: PreparedLine,
    color: Color,
    density: Density,
    direction: LayoutDirection,
    tileCache: RasterTiles = RasterTiles(),
): PreparedLineRaster {
    return PreparedLineRaster(
        line.rows.map { PreparedRowLayers(density, direction, it, color, tileCache) },
        color,
    )
}
