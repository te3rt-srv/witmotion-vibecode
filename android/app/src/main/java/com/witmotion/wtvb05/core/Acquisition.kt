package com.witmotion.wtvb05.core

import java.util.concurrent.TimeUnit

/** Bloque de muestras (filas x 4 columnas: t, ax, ay, az) en un DoubleArray plano. */
class Chunk(val data: DoubleArray) {
    val rows: Int get() = data.size / 4
}

interface AcquisitionCallbacks {
    fun onChunk(chunk: Chunk)
    fun onProgress(elapsed: Double)
}

/** Lógica de adquisición (consulta continua Modbus y ráfaga FIFO). */
object Acquisition {

    fun run(
        sensor: Sensor,
        mode: MeasMode,
        fs: Double,
        duration: Double,
        realtime: Boolean,
        srCode: Int?,
        isStopped: () -> Boolean,
        cb: AcquisitionCallbacks,
    ): String {
        return if (mode == MeasMode.POLL) {
            runPoll(sensor, fs, duration, realtime, isStopped, cb)
        } else {
            runFifo(sensor, fs, srCode ?: 0, isStopped, cb)
        }
    }

    /** Margen de espera activa al final de cada periodo (0,5 ms) tras dormir el resto. */
    private const val SPIN_NS = 500_000L

    private fun waitUntil(targetNs: Long, isStopped: () -> Boolean) {
        while (!isStopped()) {
            val rem = targetNs - System.nanoTime()
            if (rem <= 0) return
            if (rem > SPIN_NS) {
                val sleepNs = minOf(rem - SPIN_NS, 50_000_000L)
                try {
                    TimeUnit.NANOSECONDS.sleep(sleepNs)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    fun runPoll(
        sensor: Sensor,
        fs: Double,
        duration: Double,
        realtime: Boolean,
        isStopped: () -> Boolean,
        cb: AcquisitionCallbacks,
    ): String {
        val period = 1.0 / fs
        val periodNs = (period * 1e9).toLong()
        val emitEveryNs = (if (realtime) 0.05 else 0.5) * 1e9
        val rows = RowBuffer(4)
        var lost = 0
        var consec = 0
        val t0 = System.nanoTime()
        var nextT = t0
        var lastEmit = t0
        var lastProg = t0
        try {
            while (!isStopped()) {
                if ((nextT - t0) >= ((duration - 0.5 * period) * 1e9).toLong()) break
                waitUntil(nextT, isStopped)
                if (isStopped()) break
                val ts = System.nanoTime()
                val acc: DoubleArray
                try {
                    acc = sensor.readAcc()
                    consec = 0
                } catch (e: SensorError) {
                    lost++
                    consec++
                    if (consec >= 10) {
                        throw SensorError("Se perdió la comunicación con el sensor: ${e.message}")
                    }
                    nextT = maxOf(nextT + periodNs, System.nanoTime())
                    continue
                }
                val tr = System.nanoTime()
                // Marca de tiempo = punto medio entre el inicio y el fin de la lectura (relativa a t0).
                rows.add(0.5 * ((ts - t0) + (tr - t0)) / 1e9, acc[0], acc[1], acc[2])
                nextT = maxOf(nextT + periodNs, tr)       // sin ráfagas de recuperación
                if (tr - lastEmit >= emitEveryNs) {
                    cb.onChunk(Chunk(rows.toFlat()))
                    rows.clear()
                    lastEmit = tr
                }
                if (tr - lastProg >= 100_000_000L) {
                    cb.onProgress((tr - t0) / 1e9)
                    lastProg = tr
                }
            }
        } finally {
            if (rows.size > 0) cb.onChunk(Chunk(rows.toFlat()))
        }
        val parts = ArrayList<String>()
        if (isStopped()) parts.add("Medición detenida por el usuario")
        if (lost > 0) parts.add("$lost lecturas fallidas")
        return parts.joinToString(". ")
    }

    fun runFifo(
        sensor: Sensor,
        fs: Double,
        srCode: Int,
        isStopped: () -> Boolean,
        cb: AcquisitionCallbacks,
    ): String {
        sensor.ensureSamplingCode(srCode)
        val errors = ArrayList<String>()
        var data: Array<DoubleArray>? = null
        for (attempt in 0 until 3) {
            try {
                data = sensor.readFifo(fs, isStopped)
                break
            } catch (e: SensorError) {
                errors.add("Intento ${attempt + 1}: ${e.message}")
            }
        }
        if (data == null) {
            throw SensorError(errors.joinToString("\n"))
        }
        val n = data[0].size
        val flat = DoubleArray(n * 4)
        for (i in 0 until n) {
            val o = i * 4
            flat[o] = i / fs
            flat[o + 1] = data[0][i]
            flat[o + 2] = data[1][i]
            flat[o + 3] = data[2][i]
        }
        cb.onChunk(Chunk(flat))
        return ""
    }

    /** Buffer auxiliar para acumular filas antes de emitir un bloque. */
    private class RowBuffer(val cols: Int) {
        private var data = DoubleArray(64 * cols)
        private var n = 0
        val size: Int get() = n

        fun clear() {
            n = 0
        }

        fun add(vararg v: Double) {
            if ((n + 1) * cols > data.size) data = data.copyOf(data.size * 2)
            System.arraycopy(v, 0, data, n * cols, cols)
            n++
        }

        fun toFlat(): DoubleArray = data.copyOf(n * cols)
    }
}
