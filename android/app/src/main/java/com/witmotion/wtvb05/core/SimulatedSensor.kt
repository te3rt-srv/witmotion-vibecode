package com.witmotion.wtvb05.core

import java.util.Random

/** Sensor falso para probar la aplicación sin hardware. */
class SimulatedSensor : Sensor {
    override val baud: Int? = 230400

    private val t0 = System.nanoTime()
    private val rng = Random()

    private val compsF = doubleArrayOf(7.0, 18.0, 33.0, 150.0, 600.0)
    private val compsA = doubleArrayOf(0.30, 0.10, 0.05, 0.04, 0.02)
    private val scale = doubleArrayOf(1.0, 0.5, 0.8)
    private val offset = doubleArrayOf(0.02, 0.01, -1.0)
    private val phase = doubleArrayOf(0.0, 0.7, 1.4)

    override fun close() {}

    private fun signal(t: DoubleArray): Array<DoubleArray> {
        val out = Array(3) { DoubleArray(t.size) }
        for (k in 0 until 3) {
            val y = out[k]
            for (i in t.indices) {
                var s = 0.0
                for (c in compsF.indices) {
                    s += compsA[c] * kotlin.math.sin(2.0 * Math.PI * compsF[c] * t[i] + phase[k] + c)
                }
                val v = offset[k] + scale[k] * s + rng.nextGaussian() * 0.003
                y[i] = Math.round(v / Protocol.ACC_SCALE) * Protocol.ACC_SCALE
            }
        }
        return out
    }

    override fun readAcc(): DoubleArray {
        sleepMs(1)
        val t = (System.nanoTime() - t0) / 1e9
        val a = signal(doubleArrayOf(t))
        return doubleArrayOf(a[0][0], a[1][0], a[2][0])
    }

    override fun readTemperature(): Double = 30.0 + rng.nextGaussian() * 0.05

    override fun ensureSamplingCode(code: Int): Boolean = false

    override fun readFifo(fs: Double, shouldStop: () -> Boolean): Array<DoubleArray> {
        val tEnd = System.nanoTime() + (Protocol.FIFO_SAMPLES / fs * 1e9).toLong()
        while (System.nanoTime() < tEnd) {
            if (shouldStop()) throw AbortedException()
            sleepMs(5)
        }
        val t = DoubleArray(Protocol.FIFO_SAMPLES) { it / fs }
        return signal(t)
    }

    private fun sleepMs(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
