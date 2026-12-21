package app.tdcfinder

import java.nio.ByteBuffer
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Настройки поиска отверстия (в процентах, чтобы удобно крутить ползунками). */
class Params(
    var darkPct: Int = 50,     // порог: пиксель "тёмный", если яркость < среднее * darkPct/100
    var tolPct: Int = 8,       // допуск по центру, % от половины высоты кадра
    var minPct: Int = 4,       // мин. диаметр отверстия, % высоты кадра
    var maxPct: Int = 60,      // макс. диаметр отверстия, % высоты кадра
    var invert: Boolean = false // true, если отверстие светлее фона
)

/**
 * Результат анализа кадра. Координаты нормализованы: центр кадра = (0,0),
 * nx,ny в диапазоне примерно -1..1 (по высоте кадра для обеих осей, т.е. без искажений).
 */
class Result(
    val found: Boolean,
    val nx: Float = 0f,
    val ny: Float = 0f,
    val dist: Float = 9f,      // расстояние от центра кадра до центра отверстия (в долях половины высоты)
    val radius: Float = 0f,    // радиус отверстия (в долях половины высоты)
    val centered: Boolean = false
)

class HoleDetector {
    private val step = 4
    private var luma = IntArray(0)
    private var mask = BooleanArray(0)
    private var visited = BooleanArray(0)
    private var stack = IntArray(0)

    /** buf: RGBX (4 байта на пиксель), размер width*height. */
    fun analyze(buf: ByteBuffer, width: Int, height: Int, p: Params): Result {
        val w = width / step
        val h = height / step
        val n = w * h
        if (luma.size != n) {
            luma = IntArray(n); mask = BooleanArray(n); visited = BooleanArray(n); stack = IntArray(n)
        }
        var sum = 0L
        for (y in 0 until h) {
            val row = y * step * width
            for (x in 0 until w) {
                val i = (row + x * step) * 4
                val r = buf.get(i).toInt() and 0xFF
                val g = buf.get(i + 1).toInt() and 0xFF
                val b = buf.get(i + 2).toInt() and 0xFF
                val l = (r * 77 + g * 150 + b * 29) shr 8
                luma[y * w + x] = l
                sum += l
            }
        }
        val mean = sum.toFloat() / n
        val k = p.darkPct / 100f
        if (!p.invert) {
            val thr = mean * k
            for (i in 0 until n) mask[i] = luma[i] < thr
        } else {
            val thr = mean + (255f - mean) * (1f - k)
            for (i in 0 until n) mask[i] = luma[i] > thr
        }
        java.util.Arrays.fill(visited, false)

        val halfH = h / 2f
        val minD = p.minPct / 100f * h
        val maxD = p.maxPct / 100f * h
        val cx0 = w / 2f
        val cy0 = h / 2f

        var best: Result? = null
        for (start in 0 until n) {
            if (!mask[start] || visited[start]) continue
            // заливка компоненты
            var sp = 0
            stack[sp++] = start
            visited[start] = true
            var area = 0
            var sx = 0L; var sy = 0L
            var minX = w; var maxX = -1; var minY = h; var maxY = -1
            while (sp > 0) {
                val cur = stack[--sp]
                val x = cur % w
                val y = cur / w
                area++; sx += x; sy += y
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (x > 0 && mask[cur - 1] && !visited[cur - 1]) { visited[cur - 1] = true; stack[sp++] = cur - 1 }
                if (x < w - 1 && mask[cur + 1] && !visited[cur + 1]) { visited[cur + 1] = true; stack[sp++] = cur + 1 }
                if (y > 0 && mask[cur - w] && !visited[cur - w]) { visited[cur - w] = true; stack[sp++] = cur - w }
                if (y < h - 1 && mask[cur + w] && !visited[cur + w]) { visited[cur + w] = true; stack[sp++] = cur + w }
            }
            // фильтры: не касается края, размер, круглость
            if (minX == 0 || minY == 0 || maxX == w - 1 || maxY == h - 1) continue
            val dEq = sqrt(4f * area / Math.PI.toFloat())
            if (dEq < minD || dEq > maxD) continue
            val bw = (maxX - minX + 1).toFloat()
            val bh = (maxY - minY + 1).toFloat()
            val aspect = bw / bh
            if (aspect < 0.65f || aspect > 1.55f) continue
            val fill = area / (bw * bh)           // у круга ~0.785
            if (fill < 0.62f || fill > 0.92f) continue

            val cx = sx.toFloat() / area
            val cy = sy.toFloat() / area
            val dx = (cx - cx0) / halfH
            val dy = (cy - cy0) / halfH
            val dist = hypot(dx, dy)
            if (best == null || dist < best.dist) {
                best = Result(true, dx, dy, dist, dEq / 2f / halfH, dist <= p.tolPct / 100f)
            }
        }
        return best ?: Result(false)
    }
}
