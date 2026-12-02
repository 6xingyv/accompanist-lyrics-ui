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

/** Fixed-origin raster tiles are prepared off the UI thread as lines enter the working set. */
internal class PreparedRowLayers(
    density: Density,
    layoutDirection: LayoutDirection,
    row: PreparedRow,
    color: Color,
    tileCache: DisplayUnitRasterCache? = null,
) {
    val batch by lazy { createGlyphBatch() }
    val runs: Array<Array<GroupLayers>>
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
        runs = Array(row.runs.size) { runIndex ->
            val run = row.runs[runIndex]
            val builtin = DefaultLyricsProfiles.any { it === run.profile }
            fun text(unit: ProfileTextUnit): TextLayer {
                val target = if (builtin) atlas(unit.layout) else coloredAtlas()
                return target.text(run.profile, unit, color, cacheable = builtin)
            }
            Array(run.groups.size) { groupIndex ->
                val group = run.groups[groupIndex]
                val combined = group.staticText?.let { text(it) }
                GroupLayers(
                    combined?.let { GlyphQuad(it, group.staticPosition, group = group, animated = row.animated) },
                    Array(group.units.size) { unitIndex ->
                        val unit = group.units[unitIndex]
                        val tile = if (unit.text === group.staticText && combined != null) combined
                            else text(unit.text)
                        UnitLayers(
                            GlyphQuad(tile, unit.position, slot++, group, unit, row.top, row.animated),
                            group.effects.glow,
                            unit.phonetic?.let { layout ->
                                GlyphQuad(atlas(layout).phonetic(layout, color), unit.position + unit.phoneticPosition)
                            },
                        )
                    },
                )
            }
        }
        masks.finish()
        colored?.finish()
        pageCount = masks.pageCount + (colored?.pageCount ?: 0)
        hasBakedColor = colored != null
    }

    val hasGlow = runs.any { run -> run.any { it.hasGlow } }
    val hasPhonetics =
        runs.any { run -> run.any { group -> group.units.any { it.phonetic != null } } }

    internal val pages: List<ImageBitmap>
        get() = buildSet {
            for (run in runs) for (group in run) {
                group.combined?.let { add(it.image) }
                for (unit in group.units) {
                    add(unit.text.image)
                    unit.phonetic?.let { add(it.tile.image) }
                }
            }
        }.toList()
}

internal class GroupLayers(val combinedGlyph: GlyphQuad?, val units: Array<UnitLayers>) {
    val combined get() = combinedGlyph?.tile
    val hasGlow = units.any { it.glow }
}

internal class UnitLayers(val glyph: GlyphQuad, val glow: Boolean, val phonetic: GlyphQuad?) {
    val text get() = glyph.tile
}

/**
 * Only records references to already-rasterized pixels; never calls profiles or rasterizes text.
 * Layers are allocated on first animated use, rather than for every unit as a row enters the cache.
 */
internal class RowGlowLayers(
    private val scope: CacheDrawScope,
    private val raster: PreparedRowLayers,
) {
    private val glowLayers =
        Array(raster.runs.size) { r ->
            Array(raster.runs[r].size) { g ->
                arrayOfNulls<GraphicsLayer>(raster.runs[r][g].units.size)
            }
        }
    fun glow(runIndex: Int, groupIndex: Int, unitIndex: Int): GraphicsLayer? {
        val unit = raster.runs[runIndex][groupIndex].units[unitIndex]
        if (!unit.glow) return null
        return glowLayers[runIndex][groupIndex][unitIndex]
            ?: createLayer(unit.text, offscreen = true).also {
                glowLayers[runIndex][groupIndex][unitIndex] = it
            }
    }

    private fun createLayer(tile: TextLayer, offscreen: Boolean): GraphicsLayer =
        scope.obtainGraphicsLayer().apply {
            if (offscreen) compositingStrategy = CompositingStrategy.Offscreen
            record(scope, scope.layoutDirection, tile.dimensions) {
                translate(tile.padding.toFloat(), tile.padding.toFloat()) { with(tile) { draw() } }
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
    translate(-tile.padding.toFloat(), -tile.padding.toFloat()) { drawLayer(glow) }
}

internal class TextLayer(
    val source: IntOffset,
    val dimensions: IntSize,
    val padding: Int,
    val tintable: Boolean,
    val batchable: Boolean,
) {
    lateinit var page: GlyphPage
    val image get() = page.image
    private val destination = IntOffset(-padding, -padding)
    private val paint = Paint().apply { filterQuality = FilterQuality.Low }

    fun DrawScope.draw(alpha: Float = 1f, paints: RowPaints? = null) {
        paint.alpha = if (tintable && paints != null) alpha * paints.glyphAlpha else alpha
        paint.colorFilter = if (tintable) paints?.glyphTint else null
        drawContext.canvas.drawImageRect(image, source, dimensions, destination, dimensions, paint)
    }
}

/** Reuses display-unit tiles across rows while keeping shared texture pages under a byte budget. */
internal class DisplayUnitRasterCache(private val maxBytes: Long = 8L * 1024 * 1024) {
    private class PageEntry(val bytes: Long) {
        val keys = mutableSetOf<Any>()
    }

    private val tiles = mutableMapOf<Any, TextLayer>()
    private val pages = mutableMapOf<ImageBitmap, PageEntry>()
    private val pageOrder = mutableListOf<ImageBitmap>()
    private var bytes = 0L

    fun get(key: Any): TextLayer? {
        val tile = tiles[key] ?: return null
        return traceLyrics("Lyrics.displayUnitCacheHit") {
            touch(tile.image)
            tile
        }
    }

    fun add(entries: List<Pair<Any, TextLayer>>) {
        for ((key, tile) in entries) {
            val page = tile.image
            val pageEntry =
                pages.getOrPut(page) {
                    val entry = PageEntry(page.width.toLong() * page.height * 4L)
                    bytes += entry.bytes
                    entry
                }
            tiles.put(key, tile)?.let { old -> pages[old.image]?.keys?.remove(key) }
            pageEntry.keys.add(key)
            touch(page)
        }
        trim()
    }

    private fun touch(page: ImageBitmap) {
        pageOrder.remove(page)
        pageOrder.add(page)
    }

    private fun trim() {
        while (bytes > maxBytes && pageOrder.isNotEmpty()) {
            val page = pageOrder.removeAt(0)
            val entry = pages.remove(page) ?: continue
            bytes -= entry.bytes
            for (key in entry.keys) tiles.remove(key)
        }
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
    private val tileCache: DisplayUnitRasterCache?,
    private val tintable: Boolean,
) {
    private class Entry(
        val tile: TextLayer,
        val padding: Int,
        val cacheKey: Any?,
        val draw: DrawScope.() -> Unit,
    )

    private val entries = mutableListOf<Entry>()
    private val pendingTiles = mutableMapOf<Any, TextLayer>()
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
        if (!cacheable) return add(text.width, height, 32) {
            with(profile) { draw(text, drawColor, Shadow.None) }
        }
        val key = DefaultTextRasterKey(
            profile, text.layout.layoutInput, text.left, text.right, text.sourceRange, bakedColor,
        )
        return cached(key, text.width, height, 32) {
            with(profile) { draw(text, drawColor, Shadow.None) }
        }
    }

    fun phonetic(layout: TextLayoutResult, color: Color): TextLayer {
        val bakedColor = color.takeUnless { tintable }
        return cached(
            PhoneticRasterKey(layout.layoutInput, bakedColor), layout.size.width.toFloat(),
            layout.size.height, 2,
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
        tileCache?.get(key)?.let { return it }
        pendingTiles[key]?.let { return it }
        return add(textWidth, height, padding, key, draw)
    }

    private fun add(
        textWidth: Float,
        height: Int,
        padding: Int,
        cacheKey: Any? = null,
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
        val tile = TextLayer(IntOffset(x, y), size, padding, tintable, batchable = cacheKey != null)
        entries.add(Entry(tile, padding, cacheKey, draw))
        if (cacheKey != null) pendingTiles[cacheKey] = tile
        x += size.width + 2
        width = maxOf(width, x)
        shelfHeight = maxOf(shelfHeight, size.height + 2)
        return tile
    }

    fun finish() {
        if (entries.isEmpty()) return
        val image = ImageBitmap(width, y + shelfHeight)
        val page = GlyphPage(image)
        CanvasDrawScope().draw(
            density,
            layoutDirection,
            Canvas(image),
            Size(width.toFloat(), (y + shelfHeight).toFloat()),
        ) {
            for (entry in entries) {
                val tile = entry.tile
                tile.page = page
                clipRect(
                    tile.source.x.toFloat(),
                    tile.source.y.toFloat(),
                    (tile.source.x + tile.dimensions.width).toFloat(),
                    (tile.source.y + tile.dimensions.height).toFloat(),
                ) {
                    translate(
                        (tile.source.x + entry.padding).toFloat(),
                        (tile.source.y + entry.padding).toFloat(),
                        entry.draw,
                    )
                }
            }
        }
        // Upload near the viewport, not while rasterizing every line in the song.
        // Warming the entire song here evicts useful textures before they are drawn.
        pageCount++
        tileCache?.add(
            entries.mapNotNull { entry ->
                entry.cacheKey?.let { it to entry.tile }
            }
        )
        entries.clear()
        pendingTiles.clear()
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
    val pages: List<ImageBitmap> = rows.flatMap { it.pages }.distinct()
    val byteCount: Long = pages.sumOf { it.width.toLong() * it.height * 4L }

    fun matches(color: Color): Boolean =
        bakedColor == color || (bakedColor == null && color != Color.Unspecified)
}

/** Caller prepares off the UI thread and publishes the complete line only after all pages exist. */
internal fun prepareLineRaster(
    line: PreparedLine,
    color: Color,
    density: Density,
    direction: LayoutDirection,
    tileCache: DisplayUnitRasterCache? = null,
): PreparedLineRaster {
    return PreparedLineRaster(
        line.rows.map { PreparedRowLayers(density, direction, it, color, tileCache) },
        color,
    )
}
