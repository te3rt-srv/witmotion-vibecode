package com.witmotion.wtvb05.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class FftTest {

    private fun randomSignal(n: Int, seed: Long): DoubleArray {
        val r = Random(seed)
        return DoubleArray(n) { r.nextGaussian() }
    }

    private fun assertMatchesNaive(n: Int) {
        val x = randomSignal(n, 1234L + n)
        val fast = Fft.rfft(x)
        // naiveRfft devuelve la parte real en .f y la imaginaria en .amp
        val ref = Analysis.naiveRfft(x)
        assertEquals(n / 2 + 1, fast.re.size)
        assertEquals(ref.f.size, fast.re.size)
        for (k in fast.re.indices) {
            val tol = 1e-8 * maxOf(1.0, abs(ref.f[k]), abs(ref.amp[k]))
            assertEquals("re[$k] N=$n", ref.f[k], fast.re[k], tol)
            assertEquals("im[$k] N=$n", ref.amp[k], fast.im[k], tol)
        }
    }

    @Test
    fun rfft_powerOfTwo_matchesNaive() {
        for (n in intArrayOf(2, 4, 8, 16, 64, 1024, 4096)) assertMatchesNaive(n)
    }

    @Test
    fun rfft_arbitraryLength_matchesNaive() {
        for (n in intArrayOf(3, 5, 6, 7, 12, 13, 37, 100, 255)) assertMatchesNaive(n)
    }

    @Test
    fun rfft_edgeCases() {
        val empty = Fft.rfft(DoubleArray(0))
        assertEquals(0, empty.re.size)
        val one = Fft.rfft(doubleArrayOf(2.5))
        assertEquals(1, one.re.size)
        assertEquals(2.5, one.re[0], 0.0)
        assertEquals(0.0, one.im[0], 0.0)
    }

    @Test
    fun rfft_impulseAndDc() {
        // Delta en 0 → espectro plano (1 + 0i) en todos los binarios
        val n = 32
        val delta = DoubleArray(n).also { it[0] = 1.0 }
        val s = Fft.rfft(delta)
        for (k in s.re.indices) {
            assertEquals(1.0, s.re[k], 1e-12)
            assertEquals(0.0, s.im[k], 1e-12)
        }
        // Constante → sólo componente DC
        val dc = Fft.rfft(DoubleArray(n) { 3.0 })
        assertEquals(3.0 * n, dc.re[0], 1e-9)
        for (k in 1 until dc.re.size) {
            assertEquals(0.0, dc.re[k], 1e-9)
            assertEquals(0.0, dc.im[k], 1e-9)
        }
    }

    @Test
    fun fftRadix2_inverseRoundTrip() {
        val n = 64
        val re0 = randomSignal(n, 7L)
        val im0 = randomSignal(n, 8L)
        val re = re0.copyOf()
        val im = im0.copyOf()
        Fft.fftRadix2(re, im, false)
        Fft.fftRadix2(re, im, true)
        for (i in 0 until n) {
            assertEquals(re0[i], re[i], 1e-9)
            assertEquals(im0[i], im[i], 1e-9)
        }
    }
}

class AnalysisTest {

    private fun sine(n: Int, fs: Double, f0: Double, amp: Double, dc: Double = 0.0): DoubleArray =
        DoubleArray(n) { dc + amp * sin(2.0 * PI * f0 * it / fs) }

    @Test
    fun makeWindow_knownProperties() {
        val n = 64
        val rect = Analysis.makeWindow(WindowType.RECTANGULAR, n)
        assertTrue(rect.all { it == 1.0 })
        assertEquals(n.toDouble(), rect.sum(), 0.0)

        assertEquals("Hamming w[0]", 0.08, Analysis.makeWindow(WindowType.HAMMING, n)[0], 1e-12)
        for (type in listOf(WindowType.HANN, WindowType.HAMMING, WindowType.BLACKMAN)) {
            val w = Analysis.makeWindow(type, n)
            val expectedW0 = if (type == WindowType.HAMMING) 0.08 else 0.0
            assertEquals("$type w[0]", expectedW0, w[0], 1e-12)
            // Ventana periódica: w[n/2] ≈ máximo y simétrica
            assertEquals(w[1], w[n - 1], 1e-12)
            assertEquals(w[n / 4], w[3 * n / 4], 1e-12)
            assertTrue(w[n / 2] > 0.8)
        }
        assertEquals(0.5, Analysis.makeWindow(WindowType.HANN, n).sum() / n, 0.02)
        assertEquals(0.54, Analysis.makeWindow(WindowType.HAMMING, n).sum() / n, 0.02)
        assertEquals(0.42, Analysis.makeWindow(WindowType.BLACKMAN, n).sum() / n, 0.02)
    }

    @Test
    fun computeSpectrum_sineAmplitudeIsPreserved_allWindows() {
        val n = 1000
        val fs = 1000.0
        val amp = 2.5
        val x = sine(n, fs, 50.0, amp)
        for (type in WindowType.values()) {
            val sp = Analysis.computeSpectrum(x, fs, type, removeDc = false)
            assertEquals(n / 2 + 1, sp.f.size)
            assertEquals(0.0, sp.f[0], 0.0)
            assertEquals(500.0, sp.f.last(), 1e-12)
            var best = 0
            for (k in 1 until sp.amp.size) if (sp.amp[k] > sp.amp[best]) best = k
            assertEquals("$type bin", 50, best)
            assertEquals("$type amp", amp, sp.amp[best], 1e-6)
        }
    }

    @Test
    fun computeSpectrum_dcRemoval() {
        val n = 512
        val fs = 512.0
        val x = sine(n, fs, 40.0, 1.0, dc = 3.0)
        val withDc = Analysis.computeSpectrum(x, fs, WindowType.HANN, removeDc = false)
        assertEquals(3.0, withDc.amp[0], 1e-6)
        val noDc = Analysis.computeSpectrum(x, fs, WindowType.HANN, removeDc = true)
        assertEquals(0.0, noDc.amp[0], 1e-9)
        assertEquals(1.0, noDc.amp[40], 1e-6)
        // El espectro de amplitud no debe cambiar en los demás binarios por quitar DC
        assertEquals(withDc.amp[40], noDc.amp[40], 1e-9)
    }

    @Test
    fun computeSpectrum_nyquistBinIsHalved() {
        val n = 64
        val fs = 64.0
        val x = DoubleArray(n) { cos(PI * it) }            // 1 g a fs/2
        val sp = Analysis.computeSpectrum(x, fs, WindowType.RECTANGULAR, removeDc = false)
        assertEquals(1.0, sp.amp[n / 2], 1e-9)
        assertEquals(0.0, sp.amp[0], 1e-9)
        assertEquals(0.0, sp.amp[10], 1e-9)
        assertEquals(32.0, sp.f[n / 2], 1e-12)
    }

    @Test
    fun interpolate_behavesLikeNumpy() {
        val xp = doubleArrayOf(0.0, 1.0, 2.0, 3.0)
        val fp = doubleArrayOf(0.0, 10.0, 20.0, 30.0)
        val out = Analysis.interpolate(doubleArrayOf(-1.0, 0.5, 2.5, 3.0, 4.0), xp, fp)
        assertEquals(listOf(0.0, 5.0, 25.0, 30.0, 30.0), out.toList())
        // Consultas no ordenadas
        val out2 = Analysis.interpolate(doubleArrayOf(2.2, 0.2, 1.8), xp, fp)
        assertEquals(listOf(22.0, 2.0, 18.0), out2.toList())
        // Un solo punto
        val out3 = Analysis.interpolate(doubleArrayOf(1.0, 5.0), doubleArrayOf(2.0), doubleArrayOf(7.0))
        assertEquals(listOf(7.0, 7.0), out3.toList())
        // Sin puntos de referencia: salida de ceros con la misma longitud que x
        val out4 = Analysis.interpolate(doubleArrayOf(1.0, 2.0), DoubleArray(0), DoubleArray(0))
        assertEquals(listOf(0.0, 0.0), out4.toList())
    }

    @Test
    fun prepareSpectrum_requiresEnoughSamples() {
        val buf = GrowBuffer(4)
        // 10 filas → insuficiente (< 16)
        val flat10 = DoubleArray(10 * 4) { it.toDouble() }
        buf.append(flat10)
        assertNull(Analysis.prepareSpectrum(buf, WindowType.HANN, true))

        // 16 filas con t constante → intervalo nulo
        val flatT0 = DoubleArray(16 * 4)
        buf.clear()
        buf.append(flatT0)
        assertNull(Analysis.prepareSpectrum(buf, WindowType.HANN, true))

        // 16 filas con t creciente → válido
        val flat16 = DoubleArray(16 * 4)
        for (i in 0 until 16) {
            flat16[i * 4] = i * 0.1
            flat16[i * 4 + 1] = sin(2.0 * PI * i / 16.0)
        }
        buf.clear()
        buf.append(flat16)
        val input = Analysis.prepareSpectrum(buf, WindowType.HAMMING, removeDc = false)
        assertNotNull(input)
        input!!
        assertEquals(16, input.t.size)
        assertEquals(WindowType.HAMMING, input.window)
        assertTrue(!input.removeDc)
        assertTrue(input.t.contentEquals(buf.column(0)))
    }

    @Test
    fun resampleUniform_matchesInterpolate() {
        val rnd = Random(7)
        val n = 300
        val t = DoubleArray(n)
        var acc = 0.0
        for (i in 0 until n) {
            acc += 0.5 + rnd.nextDouble() * 2.0     // marcas de tiempo no uniformes crecientes
            t[i] = acc
        }
        val y = DoubleArray(n) { sin(0.07 * it) + rnd.nextDouble() * 0.1 }
        val t0 = t[0]
        val fs = 1.4
        val grid = DoubleArray(n) { t0 + it / fs }
        val expected = Analysis.interpolate(grid, t, y)
        val got = Analysis.resampleUniform(t, y, t0, fs)
        assertTrue(got.contentEquals(expected))
        val out = DoubleArray(n)
        Analysis.resampleUniformInto(t, y, t0, fs, out)
        assertTrue(out.contentEquals(expected))
    }

    @Test
    fun computeSpectrumResult_returnsNullWhenCancelled() {
        val fs = 500.0
        val n = 400
        val buf = GrowBuffer(4)
        val flat = DoubleArray(n * 4)
        for (i in 0 until n) {
            flat[i * 4] = i / fs
            flat[i * 4 + 1] = sin(2.0 * PI * 40.0 * i / fs)
            flat[i * 4 + 2] = sin(2.0 * PI * 80.0 * i / fs)
            flat[i * 4 + 3] = 0.5
        }
        buf.append(flat)
        val input = Analysis.prepareSpectrum(buf, WindowType.HANN, removeDc = true)!!
        // Cancelado desde el principio
        assertNull(Analysis.computeSpectrumResult(input, resetView = true) { true })
        // Cancelado después de empezar (a mitad del cálculo, tras el primer eje)
        var checks = 0
        val partial = Analysis.computeSpectrumResult(input, resetView = false) { ++checks >= 4 }
        assertNull(partial)
        assertTrue(checks >= 4)
        // Sin cancelación devuelve un resultado completo
        val ok = Analysis.computeSpectrumResult(input, resetView = true) { false }
        assertNotNull(ok)
        assertEquals(3, ok!!.peaks.size)
    }

    @Test
    fun computeSpectrumResult_endToEndWithJitter() {
        val fs = 1000.0
        val n = 2000
        val rnd = Random(42)
        val buf = GrowBuffer(4)
        val flat = DoubleArray(n * 4)
        val amps = doubleArrayOf(1.0, 0.5, 0.25)
        val freqs = doubleArrayOf(50.0, 120.0, 75.0)
        for (i in 0 until n) {
            val t = i / fs + (rnd.nextDouble() - 0.5) * 0.05 / fs   // jitter de marcas de tiempo
            flat[i * 4] = t
            for (k in 0 until 3) {
                flat[i * 4 + 1 + k] = 0.3 + amps[k] * sin(2.0 * PI * freqs[k] * t + k)
            }
        }
        buf.append(flat)
        val input = Analysis.prepareSpectrum(buf, WindowType.HANN, removeDc = true)!!
        val res = Analysis.computeSpectrumResult(input, resetView = true)!!
        assertEquals(n, res.n)
        assertTrue(res.resetView)
        assertEquals(n / 2 + 1, res.f.size)
        assertEquals(fs, res.fsEff, 1.0)                    // el jitter no altera fs_eff apreciablemente
        assertEquals(res.fsEff / n, res.f[1], 1e-12)
        assertEquals(0.5, res.f[1], 1e-3)
        for (k in 0 until 3) {
            assertEquals("peak freq $k", freqs[k], res.peakFreq[k], 1.0)
            assertEquals("peak amp $k", amps[k], res.peakAmp[k], 0.08)
            // El pico debe ser el máximo de su eje (excluyendo DC para este montaje)
            val a = res.amp(k)
            val i = res.peaks[k]
            assertTrue(a[i] >= a[0])
            assertEquals(res.peakFreq[k], res.f[i], 0.0)
            assertEquals(res.peakAmp[k], a[i], 0.0)
        }
        // Con removeDc=true, el binario DC queda prácticamente anulado
        for (k in 0 until 3) assertTrue(abs(res.amp(k)[0]) < 1e-3 * res.peakAmp[k])
    }

    @Test
    fun computeSpectrumResult_respectsWindowAndFlag() {
        val fs = 800.0
        val n = 800
        val buf = GrowBuffer(4)
        val flat = DoubleArray(n * 4)
        for (i in 0 until n) {
            flat[i * 4] = i / fs
            flat[i * 4 + 1] = 2.0 + sin(2.0 * PI * 100.0 * i / fs)
            flat[i * 4 + 2] = sin(2.0 * PI * 200.0 * i / fs)
            flat[i * 4 + 3] = 0.0
        }
        buf.append(flat)

        // Con removeDc = true: picos en 100 Hz (X) y 200 Hz (Y) con su amplitud real
        val input = Analysis.prepareSpectrum(buf, WindowType.BLACKMAN, removeDc = true)!!
        val res = Analysis.computeSpectrumResult(input, resetView = false)!!
        assertEquals(WindowType.BLACKMAN, res.window)
        assertTrue(res.removeDc)
        assertTrue(!res.resetView)
        assertEquals(100.0, res.peakFreq[0], 1e-9)
        assertEquals(1.0, res.peakAmp[0], 1e-6)
        assertEquals(200.0, res.peakFreq[1], 1e-9)
        assertEquals(1.0, res.peakAmp[1], 1e-6)
        // Eje Z es todo ceros: el pico queda en el primer binario no-DC
        assertEquals(0.0, res.peakAmp[2], 0.0)
        assertEquals(res.f[1], res.peakFreq[2], 0.0)
        // El binario DC queda anulado en los tres ejes
        for (k in 0 until 3) assertEquals(0.0, res.amp(k)[0], 1e-9)

        // Sin quitar DC, la fuga de la ventana Blackman hace que el binario 1 Hz domine en X
        // (igual que en el programa de PC, que busca el pico a partir del binario 1).
        val input2 = Analysis.prepareSpectrum(buf, WindowType.BLACKMAN, removeDc = false)!!
        val res2 = Analysis.computeSpectrumResult(input2, resetView = false)!!
        assertTrue(!res2.removeDc)
        assertEquals(1.0, res2.peakFreq[0], 1e-9)
        // W[1]/W[0] = -0.25/0.42 para Blackman → para DC = 2 la amplitud del binario 1 es
        // 2·DC·0.25/0.42 = 2.38095…
        assertEquals(2.0 * (2.0 * 0.25) / 0.42, res2.peakAmp[0], 1e-4)
        assertEquals(200.0, res2.peakFreq[1], 1e-9)
    }
}
