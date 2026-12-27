package com.witmotion.wtvb05.core

import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** Formato de números y exportación CSV (compatible con numpy.savetxt fmt="%.6f"). */

private fun trimZeros(s: String): String {
    if (!s.contains('.')) return s
    var end = s.length
    while (end > 0 && s[end - 1] == '0') end--
    if (end > 0 && s[end - 1] == '.') end--
    return s.substring(0, end)
}

/** Formato tipo %.6g (6 cifras significativas, notación científica si es muy grande/pequeña). */
fun fmtG(v: Double, sig: Int = 6): String {
    if (v.isNaN()) return "nan"
    if (v.isInfinite()) return if (v > 0) "inf" else "-inf"
    if (v == 0.0) return "0"
    val a = abs(v)
    if (a >= 10.0.pow(sig) || a < 1e-4) {
        val s = String.format(Locale.US, "%.${sig - 1}e", v)
        val idx = s.indexOf('e')
        val mant = trimZeros(s.substring(0, idx))
        var exp = s.substring(idx + 1)
        var sign = ""
        if (exp.startsWith("-")) {
            sign = "-"
            exp = exp.substring(1)
        } else if (exp.startsWith("+")) {
            exp = exp.substring(1)
        }
        exp = exp.trimStart('0')
        if (exp.isEmpty()) exp = "0"
        return "${mant}e$sign$exp"
    }
    val dec = maxOf(0, sig - 1 - floor(log10(a)).toInt())
    return trimZeros(String.format(Locale.US, "%.${dec}f", v))
}

/** Formato compacto para marcas de ejes (4 cifras significativas). */
fun fmtTick(v: Double): String {
    val s = fmtG(v, 4)
    return if (s == "-0") "0" else s
}

/** Igual que printf("%.6f") para valores normales (sin usar String.format, más rápido). */
fun fixed6(v: Double): String {
    if (v.isNaN()) return "nan"
    if (v.isInfinite()) return if (v > 0) "inf" else "-inf"
    if (abs(v) > 9.0e12) return String.format(Locale.US, "%.6f", v)
    val scaled = Math.round(v * 1e6)
    // Compatible con printf("%.6f") de C/numpy: los valores negativos que redondean a cero
    // (incluido -0.0) se imprimen como "-0.000000".
    val neg = scaled < 0 || (scaled == 0L && (v < 0.0 || (v == 0.0 && 1.0 / v < 0.0)))
    val a = abs(scaled)
    val ip = a / 1_000_000L
    val fp = (a % 1_000_000L).toInt()
    val sb = StringBuilder(24)
    if (neg) sb.append('-')
    sb.append(ip).append('.')
    val fs = fp.toString()
    for (z in fs.length until 6) sb.append('0')
    sb.append(fs)
    return sb.toString()
}

object Csv {
    /** Escribe cabecera + filas (columnas) con 6 decimales, separadas por coma. */
    fun write(out: OutputStream, header: String, columns: List<DoubleArray>) {
        val n = columns.firstOrNull()?.size ?: 0
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8), 1 shl 16)
        w.write(header)
        w.write("\n")
        val sb = StringBuilder(160)
        for (i in 0 until n) {
            sb.setLength(0)
            for (c in columns.indices) {
                if (c > 0) sb.append(',')
                sb.append(fixed6(columns[c][i]))
            }
            sb.append('\n')
            w.write(sb.toString())
        }
        w.flush()
    }
}
