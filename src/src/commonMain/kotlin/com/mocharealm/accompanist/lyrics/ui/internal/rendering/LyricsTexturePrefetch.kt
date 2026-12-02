package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import com.mocharealm.accompanist.lyrics.ui.composable.list.LyricsLazyListState
import com.mocharealm.accompanist.lyrics.ui.internal.diagnostics.traceLyrics
import com.mocharealm.accompanist.lyrics.ui.internal.playback.LyricsPlaybackState
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedLine
import kotlinx.coroutines.flow.collectLatest

/** A bounded GPU warm-up window, independent of text preparation and lazy item lifetimes. */
@Composable
internal fun LyricsTexturePrefetch(
    lines: List<PreparedLine?>,
    resources: LyricsRenderResources,
    playback: LyricsPlaybackState,
    state: LyricsLazyListState,
    showPhonetic: Boolean,
    focusedItem: () -> Int,
) {
    val focus by rememberUpdatedState(focusedItem)
    val phoneticShown by rememberUpdatedState(showPhonetic)
    LaunchedEffect(lines, resources, playback, state) {
        val requested = mutableSetOf<ImageBitmap>()
        snapshotFlow {
                val anchor = if (state.isManualScrolling) state.firstVisibleItemIndex
                    else maxOf(state.firstVisibleItemIndex, focus())
                val aligned = phoneticShown
                buildList {
                    fun addVisible(line: PreparedLine) {
                        if (!playback.line(line).visible.value) return
                        line.before.forEach { addVisible(it) }
                        add(line.variant(aligned))
                        line.after.forEach { addVisible(it) }
                    }
                    for (index in maxOf(0, anchor - 1)..minOf(lines.lastIndex, anchor + 6)) {
                        lines[index]?.let { addVisible(it) }
                    }
                }
            }
            .collectLatest { visible ->
                val pages = linkedSetOf<ImageBitmap>()
                for (line in visible) {
                    pages.addAll(resources.prepareRaster(line).pages)
                }
                requested.retainAll(pages)
                for (page in pages) if (page !in requested) {
                    // Schedule at most one page per frame. prepareToDraw is a platform hint,
                    // not a guarantee of residency; actual upload timing is checked in trace.
                    withFrameNanos {}
                    traceLyrics("Lyrics.prefetchTexture") { page.prepareToDraw() }
                    requested.add(page)
                }
            }
    }
}
