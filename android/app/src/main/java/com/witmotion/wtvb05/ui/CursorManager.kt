package com.witmotion.wtvb05.ui

import com.witmotion.wtvb05.core.CursorMath
import com.witmotion.wtvb05.core.CursorMode
import com.witmotion.wtvb05.core.fmtG
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Cursores verticales (Armónicos / Bandas laterales), equivalentes a los del programa de PC.
 * Puede controlar varios gráficos a la vez (los tres ejes de la forma de onda comparten cursores).
 * La matemática pura (posiciones, multiplicadores, búsquedas binarias) vive en [CursorMath].
 */
class CursorManager {
    var enabled: Boolean = false
        private set
    var mode: CursorMode = CursorMode.HARMONICS
        private set
    private val counts = mutableMapOf(
        CursorMode.HARMONICS to CursorMath.defaultCount(CursorMode.HARMONICS),
        CursorMode.SIDEBANDS to CursorMath.defaultCount(CursorMode.SIDEBANDS),
    )
    private val pos = mutableMapOf<CursorMode, Double?>(CursorMode.HARMONICS to null, CursorMode.SIDEBANDS to null)
    var spacing: Double? = null
        private set
    var activeCurve: Int = 0
    var multiAxisReadout: Boolean = false
    var plots: List<PlotView> = emptyList()
    var primary: PlotView? = null
    var onChange: (() -> Unit)? = null

    fun count(): Int = counts[mode] ?: 1
    fun position(): Double? = pos[mode]
    fun cursorMode(): CursorMode = mode

    fun multipliers(): List<Int> = CursorMath.multipliers(mode, count())

    fun lineX(m: Int): Double {
        val p = pos[mode] ?: return 0.0
        return CursorMath.lineX(mode, p, spacing ?: 1.0, m)
    }

    fun lineTag(m: Int): String = CursorMath.lineTag(mode, m)

    fun isBase(m: Int): Boolean = CursorMath.isBase(mode, m)

    fun positions(): List<Double> {
        if (pos[mode] == null) return emptyList()
        return multipliers().map { lineX(it) }
    }

    fun setEnabled(on: Boolean) {
        if (enabled == on) {
            changed()
            return
        }
        enabled = on
        if (on && (pos[mode] == null || spacing == null)) placeCursors() else changed()
    }

    fun setMode(m: CursorMode) {
        if (mode == m) {
            changed()
            return
        }
        mode = m
        if (enabled && (pos[mode] == null || spacing == null)) placeCursors() else changed()
    }

    fun setCount(n: Int) {
        counts[mode] = CursorMath.clampCount(mode, n)
        changed()
    }

    fun setPosition(x: Double) {
        pos[mode] = x
        changed()
    }

    fun setSpacing(v: Double) {
        if (v > 0.0 && v.isFinite()) {
            spacing = v
            changed()
        }
    }

    fun selectCurve(index: Int) {
        activeCurve = index
        changed()
    }

    /** Coloca los cursores en una posición por defecto dentro de la vista actual. */
    fun placeCursors() {
        val p = primary ?: return
        val (xlo, xhi) = p.visibleXRange()
        val (ylo, yhi) = p.visibleYRange()
        val m = mode
        val n = count()
        var target: Double
        if (m == CursorMode.HARMONICS) {
            val lo = max(xlo, 0.0)
            target = lo + 0.1 * (xhi - lo)
        } else {
            target = 0.5 * (xlo + xhi)
            spacing = ((xhi - xlo) / (2.0 * (n + 1))).let { if (it == 0.0) 1.0 else it }
        }
        val snap = snap2D(p, target, 0.5 * (ylo + yhi))
        if (snap != null) {
            activeCurve = snap.curve
            target = snap.x
        }
        if (m == CursorMode.HARMONICS) {
            target = positive(target, p) ?: max(xhi * 0.1, 1e-6)
        }
        pos[m] = target
        if (spacing == null) {
            val nSide = counts[CursorMode.SIDEBANDS] ?: CursorMath.defaultCount(CursorMode.SIDEBANDS)
            spacing = ((xhi - xlo) / (2.0 * (nSide + 1))).let { if (it == 0.0) 1.0 else it }
        }
        changed()
    }

    /** Si los cursores quedaron fuera del rango de los datos, los reubica. */
    fun ensureCursorsInData() {
        if (!enabled) return
        val p = primary ?: return
        val cur = pos[mode] ?: return
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (c in p.curves) {
            if (c.xs.isEmpty()) continue
            if (c.sorted) {
                lo = min(lo, c.xs.first())
                hi = max(hi, c.xs.last())
            } else {
                for (v in c.xs) {
                    if (v < lo) lo = v
                    if (v > hi) hi = v
                }
            }
        }
        if (lo > hi) return
        if (cur < lo || cur > hi) placeCursors()
    }

    class Snap(val curve: Int, val x: Double, val y: Double)

    fun activeCurveIndex(plot: PlotView): Int? {
        if (plot.curves.isEmpty()) return null
        if (activeCurve in plot.curves.indices && plot.curves[activeCurve].xs.isNotEmpty()) return activeCurve
        return plot.curves.indices.firstOrNull { plot.curves[it].xs.isNotEmpty() }
    }

    /** Dato más cercano a (mx, my) en distancia de píxeles (considera ambos ejes). */
    fun snap2D(plot: PlotView, mx: Double, my: Double): Snap? {
        val (xr0, xr1) = plot.visibleXRange()
        val (yr0, yr1) = plot.visibleYRange()
        val w = max(plot.plotWidth().toDouble(), 1.0)
        val h = max(plot.plotHeight().toDouble(), 1.0)
        val xspan = if (xr1 - xr0 != 0.0) xr1 - xr0 else 1.0
        val yspan = if (yr1 - yr0 != 0.0) yr1 - yr0 else 1.0
        var bestD = Double.MAX_VALUE
        var best: Snap? = null
        for ((ci, c) in plot.curves.withIndex()) {
            val xs = c.xs
            val ys = c.ys
            if (xs.isEmpty()) continue
            var lo = 0
            var hi = xs.size
            if (c.sorted) {
                lo = max(CursorMath.lowerBound(xs, xr0) - 1, 0)
                hi = min(CursorMath.upperBound(xs, xr1) + 1, xs.size)
                if (hi <= lo) {
                    lo = 0
                    hi = xs.size
                }
            }
            for (i in lo until hi) {
                val dx = (xs[i] - mx) / xspan * w
                val dy = (ys[i] - my) / yspan * h
                val d2 = dx * dx + dy * dy
                if (d2.isFinite() && d2 < bestD) {
                    bestD = d2
                    best = Snap(ci, xs[i], ys[i])
                }
            }
        }
        return best
    }

    /** Índice del dato de la curva ci más cercano a xq (solo eje X); null si está fuera. */
    fun nearestX(plot: PlotView, ci: Int, xq: Double): Int? {
        if (ci !in plot.curves.indices) return null
        val c = plot.curves[ci]
        return CursorMath.nearestIndex(c.xs, c.sorted, xq)
    }

    private fun positive(x: Double, plot: PlotView): Double? {
        if (x > 0) return x
        val ci = activeCurveIndex(plot) ?: return null
        var minPos = Double.POSITIVE_INFINITY
        for (v in plot.curves[ci].xs) if (v > 0 && v < minPos) minPos = v
        return if (minPos.isFinite()) minPos else null
    }

    /** Toque/clic sobre el gráfico: mueve la línea base (con ajuste al dato más cercano). */
    fun onTap(plot: PlotView, x: Double, y: Double) {
        var target = x
        val snap = snap2D(plot, x, y)
        if (snap != null) {
            activeCurve = snap.curve
            target = snap.x
        }
        if (mode == CursorMode.HARMONICS) {
            target = positive(target, plot) ?: return
        }
        pos[mode] = target
        changed()
    }

    /** Arrastra la línea lineIdx hasta (x, y) (en coordenadas de datos del gráfico tocado). */
    fun onLineDragged(plot: PlotView, lineIdx: Int, x: Double, y: Double) {
        val mults = multipliers()
        if (lineIdx !in mults.indices) return
        val m = mults[lineIdx]
        val snap = snap2D(plot, x, y)
        val sx: Double
        if (snap != null) {
            activeCurve = snap.curve
            sx = snap.x
        } else {
            sx = x
        }
        when (mode) {
            CursorMode.HARMONICS -> {
                val base = sx / m           // la línea m-ésima fija la fundamental
                if (base > 0) pos[mode] = base
            }
            CursorMode.SIDEBANDS -> {
                if (m == 0) {
                    pos[mode] = sx
                } else {
                    val p0 = pos[mode] ?: return
                    val d = (sx - p0) / m   // la línea m-ésima fija el espaciado
                    if (d > 0) spacing = d
                }
            }
        }
        changed()
    }

    fun buildReadout(): String {
        if (!enabled) return ""
        val p = primary ?: return ""
        val cur = pos[mode] ?: return ""
        val xu = if (p.xUnit.isNotEmpty()) " ${p.xUnit}" else ""
        val yu = if (p.yUnit.isNotEmpty()) " ${p.yUnit}" else ""
        val mults = multipliers()
        val sb = StringBuilder()
        if (multiAxisReadout) {
            // Forma de onda: los tres ejes comparten los mismos cursores.
            val ciX = 0
            val idxX = activeCurveIndex(p)
            val validX = idxX != null && p.curves[ciX].xs.isNotEmpty()
            // p es el gráfico X; los otros dos son plots[1] y plots[2] (Y, Z)
            if (mode == CursorMode.HARMONICS) sb.append("f1 = ").append(fmtG(cur)).append(xu)
            else sb.append("Δ = ").append(fmtG(spacing ?: 1.0)).append(xu)
            for ((lineIdx, m) in mults.withIndex()) {
                val xk = lineX(m)
                sb.append("\n").append(lineTag(m)).append(": ")
                if (!validX) {
                    sb.append("—")
                    continue
                }
                val j = nearestX(p, ciX, xk)
                if (j == null) {
                    sb.append("—")
                    continue
                }
                val xd = p.curves[ciX].xs[j]
                sb.append(fmtG(xd)).append(xu)
                for (k in plots.indices) {
                    val plot = plots[k]
                    val ci = if (k == 0) ciX else 0
                    if (ci !in plot.curves.indices) continue
                    val jj = nearestX(plot, ci, xk)
                    val axisName = plot.curves[ci].name
                    sb.append("  ").append(axisName).append(' ')
                    if (jj == null) sb.append("—") else sb.append(fmtG(plot.curves[ci].ys[jj]))
                }
                sb.append(yu)
            }
            return sb.toString()
        }

        val ci = activeCurveIndex(p)
        if (p.curves.size > 1 && ci != null) {
            sb.append("Curva ").append(p.curves[ci].name).append("  │  ")
        }
        if (mode == CursorMode.HARMONICS) sb.append("f1 = ").append(fmtG(cur)).append(xu).append("  │  ")
        else sb.append("Δ = ").append(fmtG(spacing ?: 1.0)).append(xu).append("  │  ")
        for ((lineIdx, m) in mults.withIndex()) {
            if (lineIdx > 0) sb.append("  │  ")
            val xk = lineX(m)
            sb.append(lineTag(m)).append(' ')
            if (ci == null) {
                sb.append("—")
                continue
            }
            val j = nearestX(p, ci, xk)
            if (j == null) {
                sb.append(": —")
            } else {
                val c = p.curves[ci]
                sb.append(fmtG(c.xs[j])).append(xu).append(" → ").append(fmtG(c.ys[j])).append(yu)
            }
        }
        return sb.toString()
    }

    private fun changed() {
        onChange?.invoke()
    }
}
