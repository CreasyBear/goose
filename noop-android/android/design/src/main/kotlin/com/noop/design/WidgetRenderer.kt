package com.noop.design

import android.graphics.Bitmap
import androidx.compose.ui.unit.Density
import com.noop.ui.designsystem.GooseNumeralStyle
import com.noop.ui.designsystem.WidgetSpec
import com.noop.ui.designsystem.renderGooseWidgetBitmap
import kotlin.math.sqrt

/** Render only the accent layer. Glance owns text, accessibility and native tap targets. */
object WidgetRenderer {
    const val BYTES_PER_PIXEL: Int = 4
    const val MAX_BITMAP_BYTES: Int = 512 * 1024

    /** The pixel box a [widthPx] × [heightPx] request is drawn at: scaled down evenly until it fits [maxBytes]. */
    fun fitScale(widthPx: Int, heightPx: Int, maxBytes: Int = MAX_BITMAP_BYTES): Float {
        val bytes = widthPx.toDouble() * heightPx * BYTES_PER_PIXEL
        if (widthPx < 2 || heightPx < 2 || maxBytes < BYTES_PER_PIXEL) return 0f
        // A hair under the exact ratio: the kernel rounds each side up to a whole pixel.
        if (bytes <= maxBytes) return 1f
        val scale = sqrt(maxBytes / bytes).toFloat() * 0.99f
        val cost = kotlin.math.ceil(widthPx * scale).toLong() * kotlin.math.ceil(heightPx * scale).toLong() * BYTES_PER_PIXEL
        return if (cost <= maxBytes) scale else 0f
    }

    /**
     * Draws [spec]'s plot or meter through the kernel helper. The box is scaled down in BOTH directions when it would
     * exceed the RemoteViews payload budget, so the `Image` scales it back evenly and a stroke never turns elliptical.
     * Returns the bitmap and the bytes it costs, or null when the spec is redacted, empty or the box is degenerate.
     */
    fun render(spec: WidgetSpec, widthPx: Int, heightPx: Int, density: Float, fontScale: Float = 1f): Pair<Bitmap, Int>? {
        val scale = fitScale(widthPx, heightPx)
        if (scale <= 0f || density <= 0f) return null
        val bitmap = renderGooseWidgetBitmap(
            // Only the plot layer is drawn here; the numeral stays Glance text, so no matrix is laid out above it.
            model = spec.copy(numeralStyle = GooseNumeralStyle.TABULAR),
            widthDp = widthPx / density,
            heightDp = heightPx / density,
            density = Density(density * scale, fontScale),
            layer = WidgetSpec.BitmapLayer.Accent,
        ) ?: return null
        return bitmap to bitmap.width * bitmap.height * BYTES_PER_PIXEL
    }
}
