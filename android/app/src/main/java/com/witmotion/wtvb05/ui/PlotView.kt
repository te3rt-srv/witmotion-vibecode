package com.witmotion.wtvb05.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.witmotion.wtvb05.core.CursorMath
import com.witmotion.wtvb05.core.fmtG
import com.witmotion.wtvb05.core.fmtTick
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

enum class DragMode { PAN, X, Y, XY }

/** Una curva (x, y) con su nombre y color. */
class Curve(val name: String, val color: Int) {
    var xs: DoubleArray = DoubleArray(0)
        private set
    var ys: DoubleArray = DoubleArray(0)
        private set
    var sorted: Boolean = true
        private set

    fun setData(x: DoubleArray, y: DoubleArray) {
        require(x.size == y.size) { "x.size=${x.size} != y.size=${y.size}" }
        xs = x
        ys = y
        sorted = true
        for (i in 1 until x.size) {
            if (x[i] < x[i - 1]) {
                sorted = false
                break
            }
        }
    }

    fun clear() {
        xs = DoubleArray(0)
        ys = DoubleArray(0)
        sorted = true
    }
}

/**
 * Gráfico reutilizable (curvas x-y) con zoom, desplazamiento, selección de rango,
 * pellizco, doble toque para restablecer y cursores. Dibujo propio con Canvas.
 */
class PlotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    val curves = ArrayList<Curve>()

    /** Curva activa por defecto (para gráficos de una sola curva). */
    var title: String = ""
    var xLabel: String = ""
    var xUnit: String = ""
    var yUnit: String = ""
    var showLegend: Boolean = false
    var dragMode: DragMode = DragMode.PAN
        set(value) {
            field = value
        }
    var sharedX: SharedX? = null
    var cursorManager: CursorManager? = null

    internal var autoY: Boolean = true
    private var ownAutoX: Boolean = true
    private var ownXMin: Double = 0.0
    private var ownXMax: Double = 1.0
    private var fixedYMin: Double = 0.0
    private var fixedYMax: Double = 1.0

    private var curXMin = 0.0
    private var curXMax = 1.0
    private var curYMin = 0.0
    private var curYMax = 1.0

    // Geometría del área de dibujo (px)
    private var prLeft = 0f
    private var prTop = 0f
    private var prRight = 0f
    private var prBottom = 0f

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * scaledDensity

    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1f, dp(0.8f))
        color = 0xFFE4E4E4.toInt()
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1f, dp(1f))
        color = 0xFF9E9E9E.toInt()
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(10f)
        color = 0xFF333333.toInt()
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(11f)
        color = 0xFF212121.toInt()
        typeface = Typeface.DEFAULT_BOLD
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(9.5f)
        color = 0xFF666666.toInt()
    }
    private val cursorLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(9.5f)
        color = 0xFFBF360C.toInt()
        typeface = Typeface.DEFAULT_BOLD
    }
    private val cursorLabelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCCFFFFFF.toInt()
    }
    private val cursorLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val markerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1f, dp(1.2f))
        color = Color.BLACK
    }
    private val markerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val selFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x261F77B4
    }
    private val selStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
        color = 0xFF1F77B4.toInt()
    }
    private val labelRect = RectF()
    private val path = Path()

    // Estado táctil
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var selecting = false
    private var draggedLine = -1
    private var pinching = false
    private var hadMultiTouch = false
    private var prevPinchDist = 0f
    private var prevFocusX = 0f
    private var prevFocusY = 0f
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var pendingTap: Runnable? = null

    init {
        isClickable = true
        isFocusable = false
    }

    fun addCurve(name: String, color: Int): Int {
        curves.add(Curve(name, color))
        return curves.size - 1
    }

    fun setCurveData(index: Int, x: DoubleArray, y: DoubleArray) {
        curves[index].setData(x, y)
        invalidate()
    }

    fun clearData() {
        for (c in curves) c.clear()
        invalidate()
    }

    // ------------------------------------------------------------ rangos --- //
    private fun dataXRange(): Pair<Double, Double> {
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (c in curves) {
            val xs = c.xs
            if (xs.isEmpty()) continue
            if (c.sorted) {
                lo = min(lo, xs.first())
                hi = max(hi, xs.last())
            } else {
                for (v in xs) {
                    if (v < lo) lo = v
                    if (v > hi) hi = v
                }
            }
        }
        if (lo > hi || !lo.isFinite() || !hi.isFinite()) return Pair(0.0, 1.0)
        var pad = 0.02 * (hi - lo)
        if (pad <= 0.0) pad = if (hi != 0.0) abs(hi) * 0.05 else 0.5
        return Pair(lo - pad, hi + pad)
    }

    private fun dataYRange(x0: Double, x1: Double): Pair<Double, Double> {
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (c in curves) {
            val xs = c.xs
            val ys = c.ys
            if (xs.isEmpty()) continue
            val i0: Int
            val i1: Int
            if (c.sorted) {
                i0 = CursorMath.lowerBound(xs, x0)
                i1 = CursorMath.upperBound(xs, x1)
            } else {
                i0 = 0
                i1 = xs.size
            }
            for (i in i0 until i1) {
                val v = ys[i]
                if (v.isFinite()) {
                    if (v < lo) lo = v
                    if (v > hi) hi = v
                }
            }
        }
        if (lo > hi) {
            // Sin datos visibles en X: usa el rango completo de los datos
            for (c in curves) {
                for (v in c.ys) {
                    if (v.isFinite()) {
                        if (v < lo) lo = v
                        if (v > hi) hi = v
                    }
                }
            }
        }
        if (lo > hi) return Pair(0.0, 1.0)
        var pad = 0.05 * (hi - lo)
        if (pad <= 0.0) pad = if (hi != 0.0) abs(hi) * 0.1 else 0.5
        return Pair(lo - pad, hi + pad)
    }

    private fun updateRanges() {
        val sh = sharedX
        val autoX = if (sh != null) sh.auto else ownAutoX
        if (autoX) {
            val r = dataXRange()
            curXMin = r.first
            curXMax = r.second
        } else {
            curXMin = if (sh != null) sh.min else ownXMin
            curXMax = if (sh != null) sh.max else ownXMax
        }
        if (curXMax <= curXMin || !curXMin.isFinite() || !curXMax.isFinite()) {
            val c = if (curXMin.isFinite()) curXMin else 0.0
            curXMin = c
            curXMax = c + 1.0
        }
        if (autoY) {
            val r = dataYRange(curXMin, curXMax)
            curYMin = r.first
            curYMax = r.second
        } else {
            curYMin = fixedYMin
            curYMax = fixedYMax
        }
        if (curYMax <= curYMin || !curYMin.isFinite() || !curYMax.isFinite()) {
            val c = if (curYMin.isFinite()) curYMin else 0.0
            curYMin = c
            curYMax = c + 1.0
        }
    }

    fun visibleXRange(): Pair<Double, Double> {
        updateRanges()
        return Pair(curXMin, curXMax)
    }

    fun visibleYRange(): Pair<Double, Double> {
        updateRanges()
        return Pair(curYMin, curYMax)
    }

    fun plotWidth(): Float = prRight - prLeft
    fun plotHeight(): Float = prBottom - prTop

    private fun xToPx(x: Double): Float =
        prLeft + ((x - curXMin) / (curXMax - curXMin) * (prRight - prLeft)).toFloat()

    private fun pxToX(px: Float): Double =
        curXMin + (px - prLeft) / max(prRight - prLeft, 1f) * (curXMax - curXMin)

    private fun yToPx(y: Double): Float =
        prBottom - ((y - curYMin) / (curYMax - curYMin) * (prBottom - prTop)).toFloat()

    private fun pxToY(py: Float): Double =
        curYMin + (prBottom - py) / max(prBottom - prTop, 1f) * (curYMax - curYMin)

    private fun invalidateAll() {
        val sh = sharedX
        if (sh != null) sh.invalidateAll() else invalidate()
        if (sh != null) invalidate()
    }

    private fun pinCurrentRanges() {
        updateRanges()
        val sh = sharedX
        if (sh != null) {
            sh.auto = false
            sh.min = curXMin
            sh.max = curXMax
        } else {
            ownAutoX = false
            ownXMin = curXMin
            ownXMax = curXMax
        }
        if (autoY) {
            autoY = false
            fixedYMin = curYMin
            fixedYMax = curYMax
        }
    }

    /** Fija el rango X visible (usado por la forma de onda en tiempo real). */
    fun setXView(x0: Double, x1: Double) {
        if (x1 <= x0) return
        val sh = sharedX
        if (sh != null) {
            sh.auto = false
            sh.min = x0
            sh.max = x1
            sh.invalidateAll()
        } else {
            ownAutoX = false
            ownXMin = x0
            ownXMax = x1
            invalidate()
        }
    }

    /** Vuelve al zoom por defecto (autoescalado en ambos ejes). */
    fun resetView() {
        val sh = sharedX
        if (sh != null) {
            sh.resetAll()
        } else {
            ownAutoX = true
            autoY = true
            invalidate()
        }
    }

    private fun applyZoom(xr: Pair<Double, Double>?, yr: Pair<Double, Double>?) {
        val sh = sharedX
        if (xr != null && xr.second > xr.first) {
            if (sh != null) {
                sh.auto = false
                sh.min = xr.first
                sh.max = xr.second
            } else {
                ownAutoX = false
                ownXMin = xr.first
                ownXMax = xr.second
            }
        }
        if (yr != null && yr.second > yr.first) {
            autoY = false
            fixedYMin = yr.first
            fixedYMax = yr.second
        }
        invalidateAll()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        prLeft = dp(50f)
        prTop = dp(30f)
        prRight = max(prLeft + 1f, w - dp(8f))
        prBottom = max(prTop + 1f, h - dp(24f))
    }

    // ------------------------------------------------------------- toque --- //
    private fun cursorHitLine(x: Float, y: Float): Int {
        val cm = cursorManager ?: return -1
        if (!cm.enabled) return -1
        if (x < prLeft || x > prRight || y < prTop || y > prBottom) return -1
        val positions = cm.positions()
        if (positions.isEmpty()) return -1
        val mults = cm.multipliers()
        var best = -1
        var bestD = dp(18f)
        for (i in positions.indices) {
            val d = abs(xToPx(positions[i]) - x)
            if (d <= bestD) {
                bestD = d
                best = i
            }
        }
        if (best >= 0 && best < mults.size) return best
        return -1
    }

    private fun handleTap(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        if (now - lastTapTime <= 320 && hypot(x - lastTapX, y - lastTapY) <= dp(44f)) {
            // Doble toque: restablecer zoom
            lastTapTime = 0
            pendingTap?.let { removeCallbacks(it) }
            pendingTap = null
            resetView()
            return
        }
        lastTapTime = now
        lastTapX = x
        lastTapY = y
        performClick()
        val cm = cursorManager
        if (cm == null || !cm.enabled) return
        if (x < prLeft || x > prRight || y < prTop || y > prBottom) return
        pendingTap?.let { removeCallbacks(it) }
        val runnable = Runnable {
            pendingTap = null
            updateRanges()
            cm.onTap(this, pxToX(x), pxToY(y))
        }
        pendingTap = runnable
        postDelayed(runnable, 200)
    }

    override fun onDetachedFromWindow() {
        pendingTap?.let { removeCallbacks(it) }
        pendingTap = null
        super.onDetachedFromWindow()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        updateRanges()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                dragging = false
                selecting = false
                pinching = false
                hadMultiTouch = false
                draggedLine = cursorHitLine(ev.x, ev.y)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (ev.pointerCount >= 2) {
                    hadMultiTouch = true
                    draggedLine = -1
                    selecting = false
                    dragging = false
                    pinching = true
                    prevPinchDist = hypot(
                        ev.getX(0) - ev.getX(1),
                        ev.getY(0) - ev.getY(1)
                    )
                    prevFocusX = (ev.getX(0) + ev.getX(1)) / 2f
                    prevFocusY = (ev.getY(0) + ev.getY(1)) / 2f
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (pinching && ev.pointerCount >= 2) {
                    val dist = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
                    val focusX = (ev.getX(0) + ev.getX(1)) / 2f
                    val focusY = (ev.getY(0) + ev.getY(1)) / 2f
                    if (prevPinchDist > dp(4f) && dist > dp(4f)) {
                        // Fijar rangos actuales antes de modificarlos
                        val sh = sharedX
                        var x0 = curXMin
                        var x1 = curXMax
                        var y0 = curYMin
                        var y1 = curYMax
                        if (sh != null) {
                            if (sh.auto) {
                                sh.auto = false
                                sh.min = x0
                                sh.max = x1
                            }
                        } else if (ownAutoX) {
                            ownAutoX = false
                            ownXMin = x0
                            ownXMax = x1
                        }
                        if (autoY) {
                            autoY = false
                            fixedYMin = y0
                            fixedYMax = y1
                        }
                        // Desplazamiento por movimiento del punto medio
                        val pxW = max(prRight - prLeft, 1f)
                        val pxH = max(prBottom - prTop, 1f)
                        val dxData = (prevFocusX - focusX) / pxW * (x1 - x0)
                        val dyData = (focusY - prevFocusY) / pxH * (y1 - y0)
                        x0 += dxData
                        x1 += dxData
                        y0 += dyData
                        y1 += dyData
                        // Zoom alrededor del punto medio actual
                        val scale = (prevPinchDist / dist).toDouble()
                        val fx = (focusX - prLeft) / pxW
                        val fy = (prBottom - focusY) / pxH
                        val xF = x0 + fx * (x1 - x0)
                        val yF = y0 + fy * (y1 - y0)
                        val nx0 = xF + (x0 - xF) * scale
                        val nx1 = xF + (x1 - xF) * scale
                        val ny0 = yF + (y0 - yF) * scale
                        val ny1 = yF + (y1 - yF) * scale
                        if (nx1 > nx0 && ny1 > ny0 && (nx1 - nx0).isFinite() && (ny1 - ny0).isFinite()) {
                            if (sh != null) {
                                sh.min = nx0
                                sh.max = nx1
                            } else {
                                ownXMin = nx0
                                ownXMax = nx1
                            }
                            fixedYMin = ny0
                            fixedYMax = ny1
                            invalidateAll()
                        }
                    }
                    prevPinchDist = dist
                    prevFocusX = focusX
                    prevFocusY = focusY
                    return true
                }

                if (draggedLine >= 0) {
                    val cm = cursorManager
                    if (cm != null) {
                        val idx = draggedLine
                        cm.onLineDragged(this, idx, pxToX(ev.x), pxToY(ev.y))
                    }
                    return true
                }

                if (hadMultiTouch) return true

                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    dragging = true
                    if (dragMode == DragMode.PAN) {
                        pinCurrentRanges()
                    } else {
                        selecting = true
                        lastX = ev.x
                        lastY = ev.y
                    }
                }
                if (dragging) {
                    if (dragMode == DragMode.PAN) {
                        val pxW = max(prRight - prLeft, 1f)
                        val pxH = max(prBottom - prTop, 1f)
                        val dxData = -(ev.x - lastX) / pxW * (curXMax - curXMin)
                        val dyData = (ev.y - lastY) / pxH * (curYMax - curYMin)
                        val sh = sharedX
                        if (sh != null) {
                            sh.min = curXMin + dxData
                            sh.max = curXMax + dxData
                        } else {
                            ownXMin = curXMin + dxData
                            ownXMax = curXMax + dxData
                        }
                        fixedYMin = curYMin + dyData
                        fixedYMax = curYMax + dyData
                        lastX = ev.x
                        lastY = ev.y
                        invalidateAll()
                    } else if (selecting) {
                        lastX = ev.x
                        lastY = ev.y
                        invalidate()
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (ev.pointerCount <= 2) {
                    pinching = false
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val wasPinch = pinching || hadMultiTouch
                val wasLineDrag = draggedLine >= 0
                val wasSelecting = selecting && dragging
                pinching = false
                hadMultiTouch = false
                draggedLine = -1
                selecting = false
                dragging = false
                if (wasPinch) return true
                if (wasLineDrag) return true
                if (wasSelecting && dragMode != DragMode.PAN) {
                    val x0 = min(max(downX, prLeft), prRight)
                    val x1 = min(max(ev.x, prLeft), prRight)
                    val y0 = min(max(downY, prTop), prBottom)
                    val y1 = min(max(ev.y, prTop), prBottom)
                    val zx = dragMode == DragMode.X || dragMode == DragMode.XY
                    val zy = dragMode == DragMode.Y || dragMode == DragMode.XY
                    val minPix = dp(5f)
                    val tooSmall = (zx && abs(x1 - x0) < minPix) || (zy && abs(y1 - y0) < minPix)
                    if (tooSmall) {
                        handleTap(ev.x, ev.y)
                    } else {
                        val xr = if (zx) {
                            val a = pxToX(min(x0, x1))
                            val b = pxToX(max(x0, x1))
                            Pair(min(a, b), max(a, b))
                        } else null
                        val yr = if (zy) {
                            val a = pxToY(max(y0, y1))
                            val b = pxToY(min(y0, y1))
                            Pair(min(a, b), max(a, b))
                        } else null
                        applyZoom(xr, yr)
                    }
                    return true
                }
                handleTap(ev.x, ev.y)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                pinching = false
                hadMultiTouch = false
                draggedLine = -1
                selecting = false
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    // ------------------------------------------------------------ dibujo --- //
    private fun niceTicks(minV: Double, maxV: Double, target: Int): DoubleArray {
        val span = maxV - minV
        if (!(span > 0.0) || !span.isFinite()) return doubleArrayOf(minV)
        val raw = span / max(target, 1)
        val mag = 10.0.pow(floor(log10(raw)))
        val norm = raw / mag
        val step = when {
            norm <= 1.0 -> 1.0
            norm <= 2.0 -> 2.0
            norm <= 2.5 -> 2.5
            norm <= 5.0 -> 5.0
            else -> 10.0
        } * mag
        val first = ceil(minV / step) * step
        val count = floor((maxV - first) / step + 1e-9).toInt() + 1
        if (count <= 0 || count > 200) return doubleArrayOf(minV, maxV)
        return DoubleArray(count) { first + it * step }
    }

    private fun drawCurve(canvas: Canvas, c: Curve) {
        val xs = c.xs
        val ys = c.ys
        val n = xs.size
        if (n == 0) return
        var i0 = 0
        var i1 = n
        if (c.sorted) {
            i0 = max(0, CursorMath.lowerBound(xs, curXMin) - 1)
            i1 = min(n, CursorMath.upperBound(xs, curXMax) + 1)
        }
        if (i1 - i0 < 1) return
        val count = i1 - i0
        val pW = plotWidth()
        curvePaint.color = c.color
        curvePaint.strokeWidth = dp(1.4f)
        val cols = pW.toInt().coerceAtLeast(1) + 1
        val xSpan = if (curXMax > curXMin) curXMax - curXMin else 1.0
        val xScale = pW.toDouble() / xSpan

        if (count <= 2 * cols + 8) {
            path.reset()
            var started = false
            for (i in i0 until i1) {
                val y = ys[i]
                if (!y.isFinite()) {
                    started = false
                    continue
                }
                val px = prLeft + ((xs[i] - curXMin) * xScale).toFloat()
                val py = yToPx(y)
                if (!started) {
                    path.moveTo(px, py)
                    started = true
                } else {
                    path.lineTo(px, py)
                }
            }
            canvas.drawPath(path, curvePaint)
        } else {
            // Diezmado por picos (mín/máx por columna de píxel) para muchos datos:
            // escala y desplazamiento precalculados fuera del bucle.
            val minY = DoubleArray(cols) { Double.POSITIVE_INFINITY }
            val maxY = DoubleArray(cols) { Double.NEGATIVE_INFINITY }
            val lastCol = cols - 1
            val x0 = curXMin
            for (i in i0 until i1) {
                val y = ys[i]
                if (!y.isFinite()) continue
                var col = ((xs[i] - x0) * xScale).toInt()
                if (col < 0) col = 0 else if (col > lastCol) col = lastCol
                if (y < minY[col]) minY[col] = y
                if (y > maxY[col]) maxY[col] = y
            }
            path.reset()
            for (col in 0 until cols) {
                if (minY[col] > maxY[col]) continue
                val px = prLeft + col + 0.5f
                path.moveTo(px, yToPx(maxY[col]))
                path.lineTo(px, yToPx(minY[col]))
            }
            canvas.drawPath(path, curvePaint)
        }
    }

    private fun drawCursors(canvas: Canvas) {
        val cm = cursorManager ?: return
        if (!cm.enabled) return
        val positions = cm.positions()
        if (positions.isEmpty()) return
        val mults = cm.multipliers()

        // Marcadores en los datos más cercanos (debajo de las líneas)
        for ((ci, c) in curves.withIndex()) {
            if (c.xs.isEmpty()) continue
            val fillColor = if (ci == cm.activeCurve) c.color else 0xFFFFFFFF.toInt()
            for (xk in positions) {
                val j = cm.nearestX(this, ci, xk) ?: continue
                val mx = xToPx(c.xs[j])
                val my = yToPx(c.ys[j])
                if (mx < prLeft - 2 || mx > prRight + 2 || my < prTop - 2 || my > prBottom + 2) continue
                markerFill.color = fillColor
                canvas.drawCircle(mx, my, dp(4f), markerFill)
                canvas.drawCircle(mx, my, dp(4f), markerStroke)
            }
        }

        // Líneas verticales y etiquetas
        for ((i, xk) in positions.withIndex()) {
            if (i !in mults.indices) continue
            val m = mults[i]
            val px = xToPx(xk)
            if (px < prLeft - 1 || px > prRight + 1) continue
            val base = cm.isBase(m)
            cursorLinePaint.color = if (base) 0xFFD84315.toInt() else 0xFFEF6C00.toInt()
            cursorLinePaint.strokeWidth = dp(if (base) 2.0f else 1.2f)
            cursorLinePaint.pathEffect = if (base) null else DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)
            canvas.drawLine(px, prTop, px, prBottom, cursorLinePaint)

            val text = "${cm.lineTag(m)}: ${fmtG(xk)}"
            val tw = cursorLabelPaint.measureText(text)
            val th = cursorLabelPaint.textSize
            val padH = dp(3f)
            val padV = dp(1.5f)
            var lx = px + dp(4f)
            if (lx + tw + 2 * padH > prRight) lx = px - dp(4f) - tw - 2 * padH
            lx = lx.coerceIn(prLeft + 1f, max(prLeft + 1f, prRight - tw - 2 * padH - 1f))
            val ly = prTop + (if (base) 0.03f else 0.12f) * plotHeight()
            labelRect.set(lx, ly, lx + tw + 2 * padH, ly + th + 2 * padV)
            canvas.drawRoundRect(labelRect, dp(2f), dp(2f), cursorLabelBg)
            canvas.drawText(text, lx + padH, ly + padV - cursorLabelPaint.ascent(), cursorLabelPaint)
        }
        cursorLinePaint.pathEffect = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        updateRanges()
        canvas.drawColor(Color.WHITE)
        val pW = plotWidth()
        val pH = plotHeight()
        if (pW <= 4f || pH <= 4f) return

        val xTicks = niceTicks(curXMin, curXMax, max(2, (pW / dp(62f)).toInt()))
        val yTicks = niceTicks(curYMin, curYMax, max(2, (pH / dp(32f)).toInt()))

        // Rejilla
        for (v in xTicks) {
            val px = xToPx(v)
            if (px >= prLeft - 0.5f && px <= prRight + 0.5f) canvas.drawLine(px, prTop, px, prBottom, gridPaint)
        }
        for (v in yTicks) {
            val py = yToPx(v)
            if (py >= prTop - 0.5f && py <= prBottom + 0.5f) canvas.drawLine(prLeft, py, prRight, py, gridPaint)
        }

        // Curvas y cursores (recortados al área del gráfico)
        canvas.save()
        canvas.clipRect(prLeft, prTop, prRight, prBottom)
        for (c in curves) drawCurve(canvas, c)
        drawCursors(canvas)
        if (selecting && dragging && dragMode != DragMode.PAN) {
            val x0 = min(max(downX, prLeft), prRight)
            val x1 = min(max(lastX, prLeft), prRight)
            val y0 = min(max(downY, prTop), prBottom)
            val y1 = min(max(lastY, prTop), prBottom)
            labelRect.set(min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1))
            canvas.drawRect(labelRect, selFill)
            canvas.drawRect(labelRect, selStroke)
        }
        canvas.restore()

        // Borde / ejes
        canvas.drawLine(prLeft, prTop, prLeft, prBottom, borderPaint)
        canvas.drawLine(prLeft, prBottom, prRight, prBottom, borderPaint)

        // Marcas del eje X
        val fm = tickPaint.fontMetrics
        val labelY = prBottom + dp(4f) - fm.ascent
        for (v in xTicks) {
            val px = xToPx(v)
            if (px < prLeft - 1 || px > prRight + 1) continue
            canvas.drawLine(px, prBottom, px, prBottom + dp(3f), borderPaint)
            val text = fmtTick(v)
            val tw = tickPaint.measureText(text)
            val tx = (px - tw / 2f).coerceIn(0f, max(0f, width - tw))
            canvas.drawText(text, tx, labelY, tickPaint)
        }

        // Marcas del eje Y
        for (v in yTicks) {
            val py = yToPx(v)
            if (py < prTop - 1 || py > prBottom + 1) continue
            canvas.drawLine(prLeft - dp(3f), py, prLeft, py, borderPaint)
            val text = fmtTick(v)
            val tw = tickPaint.measureText(text)
            val baseline = py - (fm.ascent + fm.descent) / 2f
            canvas.drawText(text, max(0f, prLeft - dp(5f) - tw), baseline, tickPaint)
        }

        // Título y etiqueta del eje X
        if (title.isNotEmpty()) {
            canvas.drawText(title, prLeft, prTop - dp(17f), titlePaint)
        }
        if (xLabel.isNotEmpty()) {
            canvas.drawText(xLabel, prLeft, prTop - dp(4f), subPaint)
        }
        if (showLegend) {
            var lx = prRight
            for (i in curves.indices.reversed()) {
                val c = curves[i]
                val tw = subPaint.measureText(c.name)
                lx -= tw
                subPaint.color = c.color
                canvas.drawText(c.name, lx, prTop - dp(4f), subPaint)
                lx -= dp(9f)
            }
            subPaint.color = 0xFF666666.toInt()
        }
    }
}
