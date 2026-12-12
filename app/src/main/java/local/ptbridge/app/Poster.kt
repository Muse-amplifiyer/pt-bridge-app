package local.ptbridge.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Generated poster art for Usenet Search releases without a preview
 * screenshot: a solid color per indexer with its name on it, so the
 * search results are tellable apart at a glance. Landscape, like
 * screenshot tiles, so mobile tiles are wider and fit more title
 * text. Rendered once, cached in memory.
 */
object Poster {

    private val cache = ConcurrentHashMap<String, ByteArray>()

    private val PRESET_COLORS = mapOf(
        "nzbfinder" to Color.rgb(27, 79, 114),   // deep blue
        "crawler" to Color.rgb(30, 107, 74),     // green
        "althub" to Color.rgb(94, 53, 131),      // purple
        "easynews" to Color.rgb(183, 85, 0)      // burnt orange
    )

    private val PALETTE = listOf(
        Color.rgb(146, 64, 14),
        Color.rgb(21, 101, 113),
        Color.rgb(120, 40, 60),
        Color.rgb(63, 81, 181),
        Color.rgb(85, 107, 47),
        Color.rgb(109, 76, 65)
    )

    fun png(indexerId: String, name: String): ByteArray {
        val key = indexerId + "|landscape|" + name
        cache[key]?.let { return it }
        val bytes = render(indexerId, name)
        cache[key] = bytes
        return bytes
    }

    private fun render(indexerId: String, name: String): ByteArray {
        val width = 900
        val height = 600
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bg = PRESET_COLORS[indexerId]
            ?: PALETTE[abs(indexerId.hashCode()) % PALETTE.size]
        canvas.drawColor(bg)

        // Bright inset frame so the tile reads unmistakably as a
        // poster (generated art), never as a blank/missing image.
        val frame = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 14f
            isAntiAlias = true
        }
        canvas.drawRect(
            RectF(18f, 18f, width - 18f, height - 18f), frame
        )

        // Subtle darker band at the bottom.
        val band = Paint().apply {
            color = Color.argb(70, 0, 0, 0)
            style = Paint.Style.FILL
        }
        canvas.drawRect(RectF(0f, height * 0.82f, width.toFloat(), height.toFloat()), band)

        val smallPaint = Paint().apply {
            color = Color.argb(220, 255, 255, 255)
            textSize = 44f
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.25f
        }
        canvas.drawText("USENET", width / 2f, height * 0.16f, smallPaint)
        canvas.drawText("SEARCH", width / 2f, height * 0.88f, smallPaint)

        // Indexer name, wrapped and shrunk to fit.
        val namePaint = Paint().apply {
            color = Color.WHITE
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.SANS_SERIF,
                android.graphics.Typeface.BOLD
            )
        }
        val maxWidth = width * 0.86f
        var textSize = 128f
        var lines: List<String>
        while (true) {
            namePaint.textSize = textSize
            lines = wrap(name, namePaint, maxWidth)
            val widest = lines.maxOfOrNull { namePaint.measureText(it) } ?: 0f
            if ((widest <= maxWidth && lines.size <= 4) || textSize <= 36f) break
            textSize -= 8f
        }
        val lineHeight = textSize * 1.15f
        var y = height / 2f - (lines.size - 1) * lineHeight / 2f + textSize * 0.35f
        for (line in lines) {
            canvas.drawText(line, width / 2f, y, namePaint)
            y += lineHeight
        }

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String> {
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return listOf(text)
        val lines = mutableListOf<String>()
        var current = words[0]
        for (word in words.drop(1)) {
            val candidate = "$current $word"
            if (paint.measureText(candidate) <= maxWidth) {
                current = candidate
            } else {
                lines.add(current)
                current = word
            }
        }
        lines.add(current)
        return lines
    }
}
