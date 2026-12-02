package com.mocharealm.accompanist.lyrics.ui.internal.scene

import com.mocharealm.accompanist.lyrics.ui.internal.playback.LyricsPlaybackTimeline
import com.mocharealm.accompanist.lyrics.ui.preparation.PreparedLyrics
import com.mocharealm.accompanist.lyrics.ui.internal.rendering.LyricsRenderResources

/** A scene owns prepared geometry, an on-demand raster cache and view-local playback. */
internal class LyricsScene(
    val lyrics: PreparedLyrics,
    val timeline: LyricsPlaybackTimeline,
    val resources: LyricsRenderResources,
    val items: LyricsItemMapping,
)
