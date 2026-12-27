package com.witmotion.wtvb05.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

class SpectrumXY(val f: DoubleArray, val amp: DoubleArray)

/** Copia independiente de la forma de onda, lista para calcular el espectro en segundo plano. */
class SpectrumInput(
    val t: DoubleArray,
    val ax: DoubleArray,
    val ay: DoubleArray,
    val az: DoubleArray,
    val window: WindowType,
    val removeDc: Boolean,
)

class SpectrumResult(
    val f: DoubleArray,
    val ampX: DoubleArray,
    val ampY: DoubleArray,
    val ampZ: DoubleArray,
    val fsEff: Double,
    val n: Int,
    val window: WindowType,
    val removeDc: Boolean,
    val resetView: Boolean,
    val peaks: IntArray,
    val peakFreq: DoubleArray,
    val peakAmp: DoubleArray,
) {
    fun amp(k: Int): DoubleArray = when (k) {
        0 -> ampX
        1 -> ampY
        else -> ampZ
    }
}

/** Utilidades de análisis (equivalentes a las del programa de PC). */
object Analysis {

    /** Ventana periódica de longitud n (igual que numpy con n+1 muestras y recorte). */
    fun makeWindow(window: WindowType, n: Int): DoubleArray {
        val w = DoubleArray(n)
        if (window == WindowType.RECTANGULAR) {
            w.fill(1.0)
            return w
        }
        for (k in 0 until n) {
            val a = 2.0 * PI * k / n
            w[k] = when (window) {
                WindowType.HANN -> 0.5 - 0.5 * cos(a)
                WindowType.HAMMING -> 0.54 - 0.46 * cos(a)
                WindowType.BLACKMAN -> 0.42 - 0.5 * cos(a) + 0.08 * cos(2.0 * a)
                WindowType.RECTANGULAR -> 1.0
            }
        }
        return w
    }

    /** RFFT + amplitud de un lado para una señal ya enventanada (y con DC quitada si procede). */
    private fun amplitudeSpectrum(
        windowed: DoubleArray,
        fs: Double,
        scale: Double,
        freqsOut: DoubleArray?,
    ): SpectrumXY {
        val n = windowed.size
        val spec = Fft.rfft(windowed)
        val half = n / 2 + 1
        val amp = DoubleArray(half)
        val freqs = freqsOut ?: DoubleArray(half)
        for (k in 0 until half) {
            amp[k] = sqrt(spec.re[k] * spec.re[k] + spec.im[k] * spec.im[k]) * scale
            if (freqsOut == null) freqs[k] = k * fs / n
        }
        amp[0] /= 2.0
        if (n % 2 == 0) amp[half - 1] /= 2.0
        return SpectrumXY(freqs, amp)
    }

    /**
     * Espectro de amplitud de un lado: la amplitud de una senoidal de amplitud A
     * sale como A en su unidad (g).
     */
    fun computeSpectrum(x: DoubleArray, fs: Double, window: WindowType, removeDc: Boolean): SpectrumXY {
        val n = x.size
        if (n == 0) return SpectrumXY(DoubleArray(0), DoubleArray(0))
        val work = x.copyOf()
        if (removeDc) {
            var mean = 0.0
            for (v in work) mean += v
            mean /= n
            for (i in work.indices) work[i] -= mean
        }
        val w = makeWindow(window, n)
        var sumW = 0.0
        for (i in 0 until n) {
            sumW += w[i]
            work[i] *= w[i]
        }
        val scale = if (sumW != 0.0) 2.0 / sumW else 0.0
        return amplitudeSpectrum(work, fs, scale, null)
    }

    /** Interpolación lineal equivalente a numpy.interp. */
    fun interpolate(x: DoubleArray, xp: DoubleArray, fp: DoubleArray): DoubleArray {
        val n = xp.size
        val out = DoubleArray(x.size)
        if (n == 0) return out
        if (n == 1) {
            out.fill(fp[0])
            return out
        }
        var j = 0
        for (i in x.indices) {
            val xi = x[i]
            if (xi <= xp[0]) {
                out[i] = fp[0]
                continue
            }
            if (xi >= xp[n - 1]) {
                out[i] = fp[n - 1]
                continue
            }
            while (j < n - 2 && xp[j + 1] < xi) j++
            while (j > 0 && xp[j] > xi) j--
            val x0 = xp[j]
            val x1 = xp[j + 1]
            out[i] = if (x1 == x0) fp[j] else fp[j] + (fp[j + 1] - fp[j]) * (xi - x0) / (x1 - x0)
        }
        return out
    }

    /**
     * Remuestrea [y] sobre la malla uniforme t0 + i/fs (i = 0..n-1) por interpolación lineal,
     * escribiendo el resultado en [out] (de longitud n) para reutilizar memoria entre ejes.
     */
    fun resampleUniformInto(t: DoubleArray, y: DoubleArray, t0: Double, fs: Double, out: DoubleArray) {
        val n = t.size
        if (n == 0) return
        if (n == 1) {
            out.fill(y[0])
            return
        }
        var j = 0
        for (i in 0 until n) {
            val xi = t0 + i / fs
            if (xi <= t[0]) {
                out[i] = y[0]
                continue
            }
            if (xi >= t[n - 1]) {
                out[i] = y[n - 1]
                continue
            }
            while (j < n - 2 && t[j + 1] < xi) j++
            while (j > 0 && t[j] > xi) j--
            val x0 = t[j]
            val x1 = t[j + 1]
            out[i] = if (x1 == x0) y[j] else y[j] + (y[j + 1] - y[j]) * (xi - x0) / (x1 - x0)
        }
    }

    /** Igual que resampleUniformInto pero devolviendo un array nuevo. */
    fun resampleUniform(t: DoubleArray, y: DoubleArray, t0: Double, fs: Double): DoubleArray {
        val out = DoubleArray(t.size)
        resampleUniformInto(t, y, t0, fs, out)
        return out
    }

    /**
     * Toma una copia de la forma de onda del buffer (debe llamarse en el hilo principal).
     * Devuelve null si no hay datos suficientes o el intervalo es nulo.
     */
    fun prepareSpectrum(
        buffer: GrowBuffer,
        window: WindowType,
        removeDc: Boolean,
    ): SpectrumInput? {
        val n = buffer.rows
        if (n < 16) return null
        val t = buffer.column(0)
        if (t[n - 1] - t[0] <= 0.0) return null
        return SpectrumInput(
            t = t,
            ax = buffer.column(1),
            ay = buffer.column(2),
            az = buffer.column(3),
            window = window,
            removeDc = removeDc,
        )
    }

    /**
     * Calcula el espectro (puede ejecutarse en segundo plano). Procesa los tres ejes
     * secuencialmente reutilizando la ventana y un único buffer de trabajo, y consulta
     * [isCancelled] entre ejes, tras el remuestreo y tras cada FFT: si se cancela devuelve null.
     */
    fun computeSpectrumResult(
        input: SpectrumInput,
        resetView: Boolean,
        isCancelled: () -> Boolean = { false },
    ): SpectrumResult? {
        if (isCancelled()) return null
        val t = input.t
        val n = t.size
        if (n < 16) return null
        val span = t[n - 1] - t[0]
        if (span <= 0.0) return null
        val fsEff = (n - 1) / span
        val t0 = t[0]

        val w = makeWindow(input.window, n)
        var sumW = 0.0
        for (i in 0 until n) sumW += w[i]
        val scale = if (sumW != 0.0) 2.0 / sumW else 0.0
        val half = n / 2 + 1
        val freqs = DoubleArray(half) { it * fsEff / n }

        val axes = arrayOf(input.ax, input.ay, input.az)
        val amps = arrayOfNulls<DoubleArray>(3)
        val peaks = IntArray(3)
        val peakFreq = DoubleArray(3)
        val peakAmp = DoubleArray(3)
        val work = DoubleArray(n)

        for (k in 0 until 3) {
            if (isCancelled()) return null
            resampleUniformInto(t, axes[k], t0, fsEff, work)
            if (isCancelled()) return null
            if (input.removeDc) {
                var mean = 0.0
                for (v in work) mean += v
                mean /= n
                for (i in 0 until n) work[i] -= mean
            }
            for (i in 0 until n) work[i] *= w[i]
            val sp = amplitudeSpectrum(work, fsEff, scale, freqs)
            if (isCancelled()) return null
            val a = sp.amp
            amps[k] = a
            val m = a.size
            var best = 0
            if (m > 1) {
                best = 1
                for (i in 2 until m) if (a[i] > a[best]) best = i
            }
            peaks[k] = best
            peakFreq[k] = freqs[best]
            peakAmp[k] = a[best]
        }
        if (isCancelled()) return null
        return SpectrumResult(
            f = freqs,
            ampX = amps[0]!!,
            ampY = amps[1]!!,
            ampZ = amps[2]!!,
            fsEff = fsEff,
            n = n,
            window = input.window,
            removeDc = input.removeDc,
            resetView = resetView,
            peaks = peaks,
            peakFreq = peakFreq,
            peakAmp = peakAmp,
        )
    }

    /** Para pruebas: DFT directa O(N²) usada como referencia. */
    fun naiveRfft(x: DoubleArray): SpectrumXY {
        val n = x.size
        val half = n / 2 + 1
        val re = DoubleArray(half)
        val im = DoubleArray(half)
        for (k in 0 until half) {
            var sr = 0.0
            var si = 0.0
            for (j in 0 until n) {
                val a = -2.0 * PI * j * k / n
                sr += x[j] * cos(a)
                si += x[j] * kotlin.math.sin(a)
            }
            re[k] = sr
            im[k] = si
        }
        return SpectrumXY(re, im)
    }

    @Suppress("unused")
    fun almostEqual(a: Double, b: Double, tol: Double = 1e-9): Boolean = abs(a - b) <= tol * maxOf(1.0, abs(a), abs(b))
}
