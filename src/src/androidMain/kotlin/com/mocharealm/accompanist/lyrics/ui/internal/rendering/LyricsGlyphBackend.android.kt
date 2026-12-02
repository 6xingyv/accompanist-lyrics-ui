package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import android.annotation.TargetApi
import android.graphics.BitmapShader
import android.graphics.Shader.TileMode
import android.os.Build
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.nativePaint

internal actual fun createGlyphShader(image: ImageBitmap): Shader =
    BitmapShader(image.asAndroidBitmap(), TileMode.CLAMP, TileMode.CLAMP).apply {
        if (Build.VERSION.SDK_INT >= 33) filterMode = BitmapShader.FILTER_MODE_LINEAR
    }

internal actual fun createGlyphBatch(): GlyphBatch? =
    if (Build.VERSION.SDK_INT >= 29) AndroidVerticesGlyphBatch() else null

@TargetApi(29)
internal open class AndroidVerticesGlyphBatch : GlyphBatch() {
    override fun supports(canvas: Canvas) = canvas.nativeCanvas.isHardwareAccelerated

    override fun drawVertices(
        canvas: Canvas,
        vertices: GlyphVertices,
        count: Int,
        hasVertexColors: Boolean,
        paint: Paint,
    ) {
        canvas.nativeCanvas.drawVertices(
            android.graphics.Canvas.VertexMode.TRIANGLES, count * 8, vertices.positions, 0,
            vertices.texture, 0, vertices.colors.takeIf { hasVertexColors }, 0,
            vertices.indices, 0, count * 6, paint.nativePaint,
        )
    }
}
