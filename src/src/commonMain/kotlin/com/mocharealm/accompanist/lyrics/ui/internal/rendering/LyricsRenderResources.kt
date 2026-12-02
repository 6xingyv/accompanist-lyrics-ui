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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Line rasters are prepared on demand and retained in a bounded, viewport-friendly cache. */
internal class LyricsRenderResources(
    prepared: PreparedLyrics,
    color: Color,
    private val density: Density,
    private val direction: LayoutDirection,
) {
    var paints by mutableStateOf(RowPaints(color))
        private set
    val color get() = paints.phoneticColor

    private val rasters: Map<PreparedLine, MutableState<PreparedLineRaster?>> =
        prepared.allLines.associateWith { mutableStateOf(null) }
    private val rows = prepared.allLines.flatMap { it.rows }.associateWith { RowRenderState(it) }
    private val rasterMutex = Mutex()
    private val cacheLock = LyricsResourceLock()
    private val rasterizationLock = LyricsResourceLock()
    private val displayUnitCache = DisplayUnitRasterCache()
    private val retainedLines = mutableMapOf<PreparedLine, Int>()
    private val recentlyUsed = mutableListOf<PreparedLine>()
    private val maxCachedLines = 24
    private val maxCachedBytes = 16L * 1024 * 1024
    private val rasterBytes = mutableMapOf<PreparedLine, Long>()
    private var cachedBytes = 0L

    fun rasterState(line: PreparedLine): State<PreparedLineRaster?> = rasters.getValue(line)

    fun updateColor(color: Color) {
        if (this.color != color) paints = RowPaints(color)
    }

    /** Synchronous compatibility path for renderer-level callers; UI rendering uses prepareRaster. */
    fun raster(line: PreparedLine): PreparedLineRaster {
        val color = this.color
        val cached = cacheLock.withLock { cachedRaster(line, color) }
        if (cached != null) return cached
        val raster = rasterizationLock.withLock {
            prepareLineRaster(line, color, density, direction, displayUnitCache)
        }
        return publishRaster(line, color, raster)
    }

    suspend fun prepareRaster(line: PreparedLine, color: Color = this.color): PreparedLineRaster = rasterMutex.withLock {
        val cached = cacheLock.withLock { cachedRaster(line, color) }
        if (cached != null) return@withLock traceLyrics("Lyrics.rasterLineCacheHit") { cached }
        val raster = withContext(Dispatchers.Default) {
            rasterizationLock.withLock {
                traceLyrics("Lyrics.rasterizeLine") {
                    prepareLineRaster(line, color, density, direction, displayUnitCache)
                }
            }
        }
        publishRaster(line, color, raster)
    }

    private fun cachedRaster(line: PreparedLine, color: Color): PreparedLineRaster? =
        rasters.getValue(line).value?.takeIf { it.matches(color) }?.also { touch(line) }

    private fun publishRaster(line: PreparedLine, color: Color, raster: PreparedLineRaster): PreparedLineRaster =
        cacheLock.withLock {
            cachedRaster(line, color) ?: raster.also {
                if (it.matches(this.color)) store(line, it)
            }
        }

    fun retain(line: PreparedLine) = cacheLock.withLock {
        retainedLines[line] = (retainedLines[line] ?: 0) + 1
        touch(line)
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

    private fun store(line: PreparedLine, raster: PreparedLineRaster) {
        val state = rasters.getValue(line)
        rasterBytes.put(line, raster.byteCount)?.let { cachedBytes -= it }
        cachedBytes += raster.byteCount
        state.value = raster
        touch(line)
        trim()
    }

    private fun trim() {
        while (recentlyUsed.size > maxCachedLines || cachedBytes > maxCachedBytes) {
            val oldestUnused = recentlyUsed.indexOfFirst { (retainedLines[it] ?: 0) == 0 }
            if (oldestUnused < 0) return
            val line = recentlyUsed.removeAt(oldestUnused)
            rasters.getValue(line).value = null
            rasterBytes.remove(line)?.let { cachedBytes -= it }
        }
    }

    fun row(row: PreparedRow): RowRenderState = rows.getValue(row)
}
