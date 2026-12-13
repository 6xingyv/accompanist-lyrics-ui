package com.mocharealm.accompanist.lyrics.ui.preparation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.sp
import com.mocharealm.accompanist.lyrics.ui.profile.ProfileTextUnit

class PreparedTextUnit
internal constructor(
    val text: ProfileTextUnit,
    val phonetic: TextLayoutResult?,
    internal val liftDuration: Long,
) {
    internal val liftEnd = (text.animation.start + liftDuration).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    internal val liftHeight = with(text.layout.layoutInput) {
        val size = style.fontSize
        with(density) {
            when {
                size.isSp -> size.toPx()
                size.isEm -> 14.sp.toPx() * size.value
                else -> 14.sp.toPx()
            } * 0.05f
        }
    }

    internal fun lift(time: Int): Float {
        if (time >= liftEnd) return 0f
        val elapsed = (time.toLong() - text.animation.start).coerceAtLeast(0L)
        val remaining = 1f - elapsed.toFloat() / liftDuration
        return liftHeight * remaining * remaining
    }

    internal lateinit var animation: PreparedAnimationUnit
    val width = text.width
    var phoneticPosition = Offset.Zero
        internal set

    var position = Offset.Zero
        internal set

    var animationStart = 0f
        internal set
}
