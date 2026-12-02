package com.mocharealm.accompanist.lyrics.ui.internal.rendering

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.asComposeShader
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.skiaPaint
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.VertexMode

internal actual fun createGlyphShader(image: ImageBitmap): Shader =
    image.asSkiaBitmap().apply { setImmutable() }.makeShader(sampling = SamplingMode.LINEAR).asComposeShader()

internal actual fun createGlyphBatch(): GlyphBatch? = SkiaGlyphBatch()

// Skiko exposes CPU vertices on both platforms. An eventual Mesh path can override drawBatch
// and use the same ordered quads, texture pages and clock as the Android Mesh implementation.
private class SkiaGlyphBatch : GlyphBatch() {
    override fun supports(canvas: Canvas) = true

    override fun drawVertices(
        canvas: Canvas,
        vertices: GlyphVertices,
        count: Int,
        hasVertexColors: Boolean,
        paint: Paint,
    ) {
        // Skiko accepts whole arrays; the unused tail has zero-area triangles.
        vertices.positions.fill(0f, fromIndex = count * 8)
        canvas.skiaCanvas.drawVertices(
            VertexMode.TRIANGLES, vertices.positions, vertices.colors.takeIf { hasVertexColors },
            vertices.texture, vertices.indices, BlendMode.MODULATE, paint.skiaPaint,
        )
    }
}
