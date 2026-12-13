package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedLine
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedLyrics
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedRow
import com.mocharealm.accompanist.lyrics.ui.internal.diagnostics.traceLyrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal class RasterScheduler {
    private val mutex = Mutex()
    private val foreground = MutableStateFlow(0)

    suspend fun <T> visible(block: suspend () -> T): T {
        foreground.update { it + 1 }
        return try {
            mutex.withLock { block() }
        } finally {
            foreground.update { it - 1 }
        }
    }

    suspend fun <T> prefetchRow(block: suspend () -> T): T {
        yield()
        while (true) {
            foreground.first { it == 0 }
            mutex.withLock {
                if (foreground.value == 0) return block()
            }
        }
    }
}

/** Line rasters are prepared on demand and retained in a bounded, viewport-friendly cache. */
internal class LyricsRenderResources(
    prepared: PreparedLyrics,
    color: Color,
    private val density: Density,
    private val direction: LayoutDirection,
    private val maxCachedBytes: Long = 16L * 1024 * 1024,
    private val maxCachedLines: Int = 24,
) {
    var paints by mutableStateOf(RowPaints(color))
        private set
    val color get() = paints.phoneticColor

    private val rasters: Map<PreparedLine, MutableState<PreparedLineRaster?>> =
        prepared.allLines.associateWith { mutableStateOf(null) }
    private val frames = GlyphFramePool()
    private val rows = prepared.allLines.flatMap { it.rows }.associateWith { RowRenderState(it, frames) }
    private val scheduler = RasterScheduler()
    private val cacheLock = LyricsResourceLock()
    private val rasterizationLock = LyricsResourceLock()
    private val displayUnitCache = DisplayUnitRasterCache()
    private val retainedLines = mutableMapOf<PreparedLine, Int>()
    private val recentlyUsed = mutableListOf<PreparedLine>()
    internal val cachedBytes get() = cacheLock.withLock { displayUnitCache.bytes }

    private fun newTiles() = RasterTiles { key -> cacheLock.withLock { displayUnitCache.get(key) } }

    fun rasterState(line: PreparedLine): State<PreparedLineRaster?> = rasters.getValue(line)

    fun updateColor(color: Color) {
        if (this.color != color) paints = RowPaints(color)
    }

    /** Synchronous compatibility path for renderer-level callers; UI rendering uses prepareRaster. */
    fun raster(line: PreparedLine): PreparedLineRaster {
        val color = this.color
        val cached = cacheLock.withLock { cachedRaster(line, color) }
        if (cached != null) return cached
        val tiles = newTiles()
        return publishRaster(line, color, rasterize(line, color, tiles), tiles)
    }

    private fun rasterize(line: PreparedLine, color: Color, tiles: RasterTiles): PreparedLineRaster =
        rasterizationLock.withLock {
            traceLyrics("Lyrics.rasterizeLine") {
                prepareLineRaster(line, color, density, direction, tiles)
            }
        }

    suspend fun prepareRaster(line: PreparedLine, color: Color = this.color): PreparedLineRaster {
        cacheLock.withLock { cachedRaster(line, color) }?.let {
            return traceLyrics("Lyrics.rasterLineCacheHit") { it }
        }
        return scheduler.visible {
            cacheLock.withLock { cachedRaster(line, color) }?.let { return@visible it }
            val tiles = newTiles()
            val raster = withContext(Dispatchers.Default) { rasterize(line, color, tiles) }
            publishRaster(line, color, raster, tiles)
        }
    }

    suspend fun prefetchRaster(line: PreparedLine): PreparedLineRaster {
        val color = this.color
        cacheLock.withLock { cachedRaster(line, color) }?.let { return it }
        val tiles = newTiles()
        val rows = ArrayList<PreparedRowLayers>(line.rows.size)
        for (row in line.rows) {
            val cached = scheduler.prefetchRow {
                val ready = cacheLock.withLock { cachedRaster(line, color) }
                if (ready == null) rows.add(withContext(Dispatchers.Default) {
                    rasterizationLock.withLock {
                        traceLyrics("Lyrics.prefetchRow") {
                            PreparedRowLayers(density, direction, row, color, tiles)
                        }
                    }
                })
                ready
            }
            if (cached != null) return cached
        }
        currentCoroutineContext().ensureActive()
        return publishRaster(line, color, PreparedLineRaster(rows, color), tiles)
    }

    private fun cachedRaster(line: PreparedLine, color: Color): PreparedLineRaster? =
        rasters.getValue(line).value?.takeIf { it.matches(color) }?.also { touch(line) }

    private fun publishRaster(line: PreparedLine, color: Color, raster: PreparedLineRaster, tiles: RasterTiles): PreparedLineRaster =
        cacheLock.withLock {
            cachedRaster(line, color) ?: raster.also {
                if (it.matches(this.color)) store(line, it, tiles)
            }
        }

    fun retain(line: PreparedLine) = cacheLock.withLock {
        retainedLines[line] = (retainedLines[line] ?: 0) + 1
        if (rasters.getValue(line).value != null) touch(line)
    }

    fun release(line: PreparedLine) = cacheLock.withLock {
        val count = retainedLines[line] ?: return@withLock
        if (count <= 1) retainedLines.remove(line) else retainedLines[line] = count - 1
        trim()
    }

    private fun touch(line: PreparedLine) {
        recentlyUsed.remove(line)
        recentlyUsed.add(line)
    }

    private fun store(line: PreparedLine, raster: PreparedLineRaster, tiles: RasterTiles) {
        val state = rasters.getValue(line)
        displayUnitCache.retain(raster, tiles)
        state.value?.let(displayUnitCache::release)
        state.value = raster
        touch(line)
        trim()
    }

    private fun trim() {
        displayUnitCache.trimUnused(maxCachedBytes)
        while (recentlyUsed.size > maxCachedLines || displayUnitCache.bytes > maxCachedBytes) {
            val oldestUnused = recentlyUsed.indexOfFirst { (retainedLines[it] ?: 0) == 0 }
            if (oldestUnused < 0) return
            val line = recentlyUsed.removeAt(oldestUnused)
            val state = rasters.getValue(line)
            state.value?.let(displayUnitCache::release)
            state.value = null
            displayUnitCache.trimUnused(maxCachedBytes)
        }
    }

    fun row(row: PreparedRow): RowRenderState = rows.getValue(row)
}
