package com.witmotion.wtvb05.core

import kotlin.math.abs

/** Modo de los cursores verticales: armónicos (múltiplos de la fundamental) o bandas laterales. */
enum class CursorMode { HARMONICS, SIDEBANDS }

/**
 * Matemáticas puras de los cursores (sin dependencias de Android) para poder probarlas en JVM.
 * Los cursores de armónicos son líneas en m·f1 (m = 1..n); los de bandas laterales en
 * centro + m·Δ (m = -n..n), de modo que m = 0 es la línea central.
 */
object CursorMath {
    const val MAX_HARMONICS = 20
    const val MAX_SIDEBANDS = 10

    fun defaultCount(mode: CursorMode): Int = if (mode == CursorMode.HARMONICS) 5 else 2

    fun clampCount(mode: CursorMode, n: Int): Int =
        n.coerceIn(1, if (mode == CursorMode.HARMONICS) MAX_HARMONICS else MAX_SIDEBANDS)

    /** Multiplicadores m de las líneas: 1..n para armónicos; -n..n para bandas laterales. */
    fun multipliers(mode: CursorMode, count: Int): List<Int> =
        if (mode == CursorMode.HARMONICS) (1..count).toList() else (-count..count).toList()

    fun lineX(mode: CursorMode, position: Double, spacing: Double, m: Int): Double =
        if (mode == CursorMode.HARMONICS) m * position else position + m * spacing

    fun lineTag(mode: CursorMode, m: Int): String =
        if (mode == CursorMode.HARMONICS) "H$m" else if (m == 0) "C" else if (m > 0) "+$m" else "$m"

    /** Línea base: H1 en armónicos, la central (m = 0) en bandas laterales. */
    fun isBase(mode: CursorMode, m: Int): Boolean = m == (if (mode == CursorMode.HARMONICS) 1 else 0)

    /** Búsqueda binaria: primer índice con xs[i] >= v. */
    fun lowerBound(xs: DoubleArray, v: Double): Int {
        var lo = 0
        var hi = xs.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (xs[mid] < v) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** Búsqueda binaria: primer índice con xs[i] > v. */
    fun upperBound(xs: DoubleArray, v: Double): Int {
        var lo = 0
        var hi = xs.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (xs[mid] <= v) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /**
     * Índice del dato de abscisa más cercano a [xq].
     * Si [sorted] es true usa búsqueda binaria y devuelve null cuando [xq] queda fuera del rango
     * de datos (con un margen de un paso medio entre muestras).
     */
    fun nearestIndex(xs: DoubleArray, sorted: Boolean, xq: Double): Int? {
        if (xs.isEmpty() || xq.isNaN()) return null
        if (!sorted) {
            var best = 0
            var bestD = Double.MAX_VALUE
            for (i in xs.indices) {
                val d = abs(xs[i] - xq)
                if (d < bestD) {
                    bestD = d
                    best = i
                }
            }
            return best
        }
        val j0 = lowerBound(xs, xq)
        var best = -1
        var bestD = Double.MAX_VALUE
        for (k in intArrayOf(j0 - 1, j0)) {
            if (k in xs.indices) {
                val d = abs(xs[k] - xq)
                if (d < bestD) {
                    bestD = d
                    best = k
                }
            }
        }
        if (best < 0) return null
        val step = (xs.last() - xs.first()) / maxOf(xs.size - 1, 1)
        if (xq < xs.first() - step || xq > xs.last() + step) return null
        return best
    }
}
