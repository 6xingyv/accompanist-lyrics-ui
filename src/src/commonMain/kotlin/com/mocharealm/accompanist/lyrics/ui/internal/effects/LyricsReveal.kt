package com.mocharealm.accompanist.lyrics.ui.internal.effects

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.constrainHeight
import kotlin.math.roundToInt

/** Captions own their transition lifetime independently of playback follow requests. */
internal class LyricsCaptionTransitions {
    val states = mutableStateMapOf<Any, MutableTransitionState<Boolean>>()
    val idle get() = states.values.all { it.isIdle }
}

internal val LocalLyricsCaptionTransitions = staticCompositionLocalOf<LyricsCaptionTransitions?> { null }

/** Transition owns size and effects together, so exit content survives until both have settled. */
@Composable
internal fun LyricsReveal(
    visible: Boolean,
    animateInitial: Boolean = false,
    keepContent: Boolean = false,
    origin: TransformOrigin = TransformOrigin.Center,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current.density
    val blur = remember(density) { lyricsRevealBlurEffects(density) }
    val visibility = remember { MutableTransitionState(if (animateInitial) false else visible) }
    visibility.targetState = visible
    val captionTransitions = LocalLyricsCaptionTransitions.current
    if (keepContent && captionTransitions != null) {
        DisposableEffect(captionTransitions, visibility) {
            captionTransitions.states[visibility] = visibility
            onDispose { captionTransitions.states.remove(visibility) }
        }
    }
    val transition = rememberTransition(visibility, label = "lyricsVisibility")
    val progress =
        transition.animateFloat(transitionSpec = { LyricsRevealSpring }, label = "lyricsReveal") {
            if (it) 1f else 0f
        }
    val shouldDraw = remember(progress) { derivedStateOf { progress.value > 0f } }
    // Retain the fixed-size content until this same progress has completely settled.
    // Height and effects share one spring, including interrupted/reversed transitions.
    if (keepContent || visibility.currentState || visibility.targetState) {
        val modifier = remember(progress, origin, blur, shouldDraw) {
            var measuredHeight = -1
            var minimumHeight = -1
            lateinit var revealedHeight: State<Int>
            Modifier.layout { measurable, constraints ->
                    val childConstraints = if (constraints.minHeight == 0) constraints else constraints.copy(minHeight = 0)
                    val placeable = measurable.measure(childConstraints)
                    if (measuredHeight != placeable.height || minimumHeight != constraints.minHeight) {
                        val fullHeight = placeable.height
                        measuredHeight = fullHeight
                        minimumHeight = constraints.minHeight
                        revealedHeight = derivedStateOf(structuralEqualityPolicy()) {
                            constraints.constrainHeight((fullHeight * progress.value.coerceIn(0f, 1f)).roundToInt())
                        }
                    }
                    val height = revealedHeight.value
                    val offset = ((height - placeable.height) * origin.pivotFractionY).roundToInt()
                    val visualLines = HashMap<AlignmentLine, Int>(3)
                    visualLines[LyricsVisualTop] = offset
                    visualLines[LyricsVisualBottom] = placeable.height + offset
                    layout(
                        placeable.width,
                        height,
                        visualLines,
                    ) {
                        // Alignment queries can force child placement. Do them after this
                        // parent is placed, when Android's spatial index knows the parent.
                        val top = placeable[LyricsVisualTop].let {
                            if (it == AlignmentLine.Unspecified) 0 else minOf(0, it)
                        }
                        val bottom = placeable[LyricsVisualBottom].let {
                            if (it == AlignmentLine.Unspecified) placeable.height
                            else maxOf(placeable.height, it)
                        }
                        val hidden = !shouldDraw.value
                        visualLines[LyricsVisualTop] = if (hidden) 0 else top + offset
                        visualLines[LyricsVisualBottom] = if (hidden) 0 else bottom + offset
                        placeable.place(0, offset)
                    }
                }
                .lyricsVisualLayer(observePaint = { progress.value }) {
                    val value = progress.value
                    transformOrigin = origin
                    scaleX = revealScale(value)
                    scaleY = scaleX
                    alpha = revealAlpha(value)
                    renderEffect = if (value > 0f) blur[revealBlurIndex(value)] else null
                }
                .drawWithContent { if (shouldDraw.value) drawContent() }
        }
        Box(modifier) { content() }
    }
}
