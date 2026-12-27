package com.witmotion.wtvb05.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * FFT propia en Kotlin (sin dependencias nativas).
 *  - Potencias de 2: Cooley-Tukey radix-2 iterativo.
 *  - Cualquier otro N: algoritmo de Bluestein (convolución con FFT de tamaño potencia de 2),
 *    equivalente a numpy.fft.rfft para cualquier longitud.
 */
object Fft {

    class ComplexSpectrum(val re: DoubleArray, val im: DoubleArray)

    fun nextPow2(n: Int): Int {
        var p = 1
        while (p < n) p = p shl 1
        return p
    }

    fun isPowerOfTwo(n: Int): Boolean = n > 0 && (n and (n - 1)) == 0

    /** FFT compleja en sitio. [inverse] = true para la transformada inversa (divide por N). */
    fun fftRadix2(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        val n = re.size
        if (n <= 1) return

        // Reordenamiento por inversión de bits
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        val dir = if (inverse) 1.0 else -1.0
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = dir * 2.0 * PI / len
            val twRe = DoubleArray(half)
            val twIm = DoubleArray(half)
            for (k in 0 until half) {
                val a = ang * k
                twRe[k] = cos(a)
                twIm[k] = sin(a)
            }
            var start = 0
            while (start < n) {
                for (k in 0 until half) {
                    val i0 = start + k
                    val i1 = i0 + half
                    val xr = re[i1]
                    val xi = im[i1]
                    val vr = xr * twRe[k] - xi * twIm[k]
                    val vi = xr * twIm[k] + xi * twRe[k]
                    re[i1] = re[i0] - vr
                    im[i1] = im[i0] - vi
                    re[i0] += vr
                    im[i0] += vi
                }
                start += len
            }
            len = len shl 1
        }

        if (inverse) {
            val inv = 1.0 / n
            for (i in 0 until n) {
                re[i] *= inv
                im[i] *= inv
            }
        }
    }

    // Caché del kernel de Bluestein (sólo depende de N); los arrays no se modifican tras crearse.
    // Para N grandes (m > 2^18, p. ej. 2^21 = 33 MB) no se cachea: se libera al terminar la FFT.
    private const val MAX_CACHED_KERNEL_M = 1 shl 18
    private var cacheN = -1
    private var cacheBRe: DoubleArray? = null
    private var cacheBIm: DoubleArray? = null

    @Synchronized
    private fun bluesteinKernel(n: Int, wRe: DoubleArray, wIm: DoubleArray): ComplexSpectrum {
        if (cacheN == n) {
            val cr = cacheBRe!!
            val ci = cacheBIm!!
            return ComplexSpectrum(cr, ci)
        }
        val m = nextPow2(2 * n - 1)
        val bRe = DoubleArray(m)
        val bIm = DoubleArray(m)
        bRe[0] = 1.0
        for (k in 1 until n) {
            // b[t] = conj(w[t]) = exp(+i*pi*t^2/n), par en t
            bRe[k] = wRe[k]
            bIm[k] = -wIm[k]
            bRe[m - k] = wRe[k]
            bIm[m - k] = -wIm[k]
        }
        fftRadix2(bRe, bIm, false)
        if (m <= MAX_CACHED_KERNEL_M) {
            cacheN = n
            cacheBRe = bRe
            cacheBIm = bIm
        } else {
            cacheN = -1
            cacheBRe = null
            cacheBIm = null
        }
        return ComplexSpectrum(bRe, bIm)
    }

    /** Transformada real (rfft) de longitud arbitraria; devuelve n/2+1 binarios. */
    fun rfft(x: DoubleArray): ComplexSpectrum {
        val n = x.size
        if (n == 0) return ComplexSpectrum(DoubleArray(0), DoubleArray(0))
        if (n == 1) return ComplexSpectrum(doubleArrayOf(x[0]), doubleArrayOf(0.0))

        val half = n / 2 + 1

        if (isPowerOfTwo(n)) {
            val re = DoubleArray(n)
            System.arraycopy(x, 0, re, 0, n)
            val im = DoubleArray(n)
            fftRadix2(re, im, false)
            return ComplexSpectrum(re.copyOf(half), im.copyOf(half))
        }

        val wRe = DoubleArray(n)
        val wIm = DoubleArray(n)
        val twoN = 2L * n
        for (k in 0 until n) {
            val kk = (k.toLong() * k.toLong()) % twoN
            val ang = -PI * kk / n
            wRe[k] = cos(ang)
            wIm[k] = sin(ang)
        }

        val kernel = bluesteinKernel(n, wRe, wIm)
        val bRe = kernel.re
        val bIm = kernel.im
        val m = bRe.size

        val aRe = DoubleArray(m)
        val aIm = DoubleArray(m)
        for (k in 0 until n) {
            aRe[k] = x[k] * wRe[k]
            aIm[k] = x[k] * wIm[k]
        }
        fftRadix2(aRe, aIm, false)
        for (k in 0 until m) {
            val ar = aRe[k]
            val ai = aIm[k]
            aRe[k] = ar * bRe[k] - ai * bIm[k]
            aIm[k] = ar * bIm[k] + ai * bRe[k]
        }
        fftRadix2(aRe, aIm, true)

        val outRe = DoubleArray(half)
        val outIm = DoubleArray(half)
        for (k in 0 until half) {
            outRe[k] = wRe[k] * aRe[k] - wIm[k] * aIm[k]
            outIm[k] = wRe[k] * aIm[k] + wIm[k] * aRe[k]
        }
        return ComplexSpectrum(outRe, outIm)
    }
}
