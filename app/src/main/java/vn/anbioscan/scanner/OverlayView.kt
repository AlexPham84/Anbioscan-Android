package vn.anbioscan.scanner

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View

class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var cards: List<DetectedCard> = emptyList()
    private var frameW = 1
    private var frameH = 1

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#10B981")
        style = Paint.Style.STROKE
        strokeWidth = 7f
    }
    private val topEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 9f
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399")
        textSize = 40f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    fun updateDetections(newCards: List<DetectedCard>, w: Int, h: Int) {
        cards = newCards
        frameW = maxOf(1, w)
        frameH = maxOf(1, h)
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cards.isEmpty()) return
        val sx = width.toFloat() / frameW
        val sy = height.toFloat() / frameH
        val scale = maxOf(sx, sy)
        val dx = (width - frameW * scale) * 0.5f
        val dy = (height - frameH * scale) * 0.5f

        for (c in cards) {
            if (c.corners.size < 4) continue
            val pts = c.corners.map { PointF(it.x * scale + dx, it.y * scale + dy) }
            val path = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                lineTo(pts[1].x, pts[1].y)
                lineTo(pts[2].x, pts[2].y)
                lineTo(pts[3].x, pts[3].y)
                close()
            }
            canvas.drawPath(path, boxPaint)
            canvas.drawLine(pts[0].x, pts[0].y, pts[1].x, pts[1].y, topEdgePaint)

            val cx = (pts[0].x + pts[2].x) * 0.5f
            val cy = (pts[0].y + pts[2].y) * 0.5f
            val label = "#%03d: %s".format(c.id, c.answer)
            canvas.drawRoundRect(cx - 105f, cy - 34f, cx + 105f, cy + 34f, 16f, 16f, bgPaint)
            canvas.drawText(label, cx, cy + 14f, txtPaint)
        }
    }
}
