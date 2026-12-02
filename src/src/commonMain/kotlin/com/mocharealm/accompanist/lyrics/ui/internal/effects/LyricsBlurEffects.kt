package com.mocharealm.accompanist.lyrics.ui.internal.effects

import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import com.mocharealm.accompanist.lyrics.ui.internal.rendering.LyricsResourceLock
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalAtomicApi::class)
internal class LyricsBlurEffects(private val radiusStep: Float, private val edge: TileMode) {
    private val lock = LyricsResourceLock()
    private val levels by lazy { AtomicArray<RenderEffect?>(65) { null } }

    operator fun get(index: Int): RenderEffect? {
        if (index == 0) return null
        return levels.loadAt(index) ?: lock.withLock {
            levels.loadAt(index) ?: BlurEffect(radiusStep * index, radiusStep * index, edge).also {
                levels.storeAt(index, it)
            }
        }
    }
}

private val revealBlurLock = LyricsResourceLock()
private val revealBlurByDensity = mutableMapOf<Float, LyricsBlurEffects>()

internal fun lyricsRevealBlurEffects(density: Float): LyricsBlurEffects =
    revealBlurLock.withLock {
        revealBlurByDensity.getOrPut(density) { LyricsBlurEffects(8f * density / 64f, TileMode.Decal) }
    }

internal val LyricsGlowBlurEffects = LyricsBlurEffects(10f / 64f, TileMode.Decal)
internal val LyricsFocusBlurEffects = LyricsBlurEffects(1f, TileMode.Clamp)
