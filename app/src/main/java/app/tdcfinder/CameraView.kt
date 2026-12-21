package app.tdcfinder

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View

/** Рисует кадр с эндоскопа и поверх него перекрестие, допуск и найденное отверстие. */
class CameraView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : View(c, a) {
    @Volatile var bitmap: Bitmap? = null
    @Volatile var result: Result? = null
    @Volatile var locked = false
    @Volatile var tolPct = 8

    private val dst = RectF()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val bmp = bitmap ?: return
        val s = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val dw = bmp.width * s
        val dh = bmp.height * s
        dst.set((width - dw) / 2f, (height - dh) / 2f, (width + dw) / 2f, (height + dh) / 2f)
        canvas.drawBitmap(bmp, null, dst, null)

        val cx = dst.centerX()
        val cy = dst.centerY()
        val half = dh / 2f
        val res = result
        val col = when {
            locked -> Color.rgb(0, 230, 70)
            res != null && res.found -> Color.YELLOW
            else -> Color.rgb(255, 80, 80)
        }

        // допуск и перекрестие
        p.style = Paint.Style.STROKE; p.strokeWidth = 3f; p.color = col
        canvas.drawCircle(cx, cy, half * tolPct / 100f, p)
        p.strokeWidth = 2f
        canvas.drawLine(cx - 40, cy, cx + 40, cy, p)
        canvas.drawLine(cx, cy - 40, cx, cy + 40, p)

        // найденное отверстие
        if (res != null && res.found) {
            p.strokeWidth = 4f; p.color = if (locked) Color.rgb(0, 230, 70) else Color.CYAN
            val hx = cx + res.nx * half
            val hy = cy + res.ny * half
            canvas.drawCircle(hx, hy, max(res.radius * half, 6f), p)
            p.strokeWidth = 2f
            canvas.drawLine(cx, cy, hx, hy, p)
        }

        if (locked) {
            p.style = Paint.Style.FILL; p.color = Color.argb(170, 0, 120, 30)
            canvas.drawRect(dst.left, dst.top, dst.right, dst.top + dh * 0.18f, p)
            text.textSize = dh * 0.11f
            canvas.drawText("ВМТ НАЙДЕНО", cx, dst.top + dh * 0.13f, text)
        }
    }

    private fun max(a: Float, b: Float) = if (a > b) a else b
}
