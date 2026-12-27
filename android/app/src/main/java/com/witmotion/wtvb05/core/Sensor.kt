package com.witmotion.wtvb05.core

import java.io.ByteArrayOutputStream
import java.io.IOException

class SensorError(message: String) : Exception(message)

class AbortedException : Exception()

/** Acceso de bajo nivel al puerto serie (USB serie en Android, o un doble en pruebas). */
interface SerialPortIo {
    val baud: Int

    @Throws(IOException::class)
    fun write(data: ByteArray)

    /** Lee hasta [maxLen] bytes; devuelve un array vacío si vence [timeoutMs]. */
    @Throws(IOException::class)
    fun read(maxLen: Int, timeoutMs: Int): ByteArray

    /** Descarta los bytes pendientes en la entrada. */
    fun resetInput()

    /** Descarta bytes pendientes hasta que el puerto quede silencioso (máx. [maxSeconds]). */
    fun drain(maxSeconds: Double = 12.0)

    fun close()
}

/** Sensor WTVB05 accesible por Modbus RTU. */
interface Sensor {
    val baud: Int?
    fun readAcc(): DoubleArray
    fun readTemperature(): Double
    fun ensureSamplingCode(code: Int): Boolean
    fun readFifo(fs: Double, shouldStop: () -> Boolean): Array<DoubleArray>
    fun close()
}

/** Acceso al WTVB05 por Modbus RTU sobre un puerto serie. */
class ModbusSensor(
    private val port: SerialPortIo,
    override val baud: Int,
    private val address: Int,
) : Sensor {

    override fun close() {
        try {
            port.close()
        } catch (_: Exception) {
        }
    }

    // -- bajo nivel --------------------------------------------------------- //
    // No se vacía la entrada antes de cada petición (en algunos drivers USB puede costar
    // latencia o bloquear); sólo se marca "sucia" tras una respuesta incompleta o un error.
    private var inputDirty = false

    private fun txrx(req: ByteArray, expected: Int): ByteArray {
        try {
            if (inputDirty) {
                port.resetInput()
                inputDirty = false
            }
            port.write(req)
            val resp = readUpTo(expected, 300)
            if (resp.size < expected) inputDirty = true
            return resp
        } catch (e: IOException) {
            inputDirty = true
            throw SensorError("Error del puerto serie: ${e.message}")
        }
    }

    private fun readUpTo(expected: Int, timeoutMs: Long): ByteArray {
        val out = ByteArray(expected)
        var got = 0
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (got < expected) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) break
            val chunk = port.read(expected - got, remainingMs)
            if (chunk.isEmpty()) break
            val n = minOf(chunk.size, expected - got)
            System.arraycopy(chunk, 0, out, got, n)
            got += n
        }
        return out.copyOf(got)
    }

    private fun check(resp: ByteArray, expected: Int, func: Int) {
        if (resp.isEmpty()) {
            inputDirty = true
            throw SensorError(
                "Sin respuesta del sensor (revisa puerto, baudios, " +
                    "dirección Modbus y cableado A/B)."
            )
        }
        if (resp.size >= 3 && (resp[1].toInt() and 0xFF) == (func or 0x80)) {
            inputDirty = true
            throw SensorError("El sensor devolvió excepción Modbus 0x%02X.".format(resp[2].toInt() and 0xFF))
        }
        if (resp.size < expected) {
            inputDirty = true
            throw SensorError("Respuesta incompleta (${resp.size}/$expected bytes).")
        }
        if ((resp[0].toInt() and 0xFF) != address || (resp[1].toInt() and 0xFF) != func) {
            inputDirty = true
            throw SensorError("Respuesta inesperada: ${Protocol.hex(resp)}")
        }
        val crc = Protocol.crc16(resp, 0, resp.size - 2)
        val got = (resp[resp.size - 2].toInt() and 0xFF) or ((resp[resp.size - 1].toInt() and 0xFF) shl 8)
        if (crc != got) {
            inputDirty = true
            throw SensorError("CRC incorrecto en la respuesta.")
        }
    }

    // -- registros ---------------------------------------------------------- //
    fun readRegisters(reg: Int, count: Int): IntArray {
        val req = Protocol.buildFrame(address, 0x03, reg, count)
        val expected = 5 + 2 * count
        val resp = txrx(req, expected)
        check(resp, expected, 0x03)
        if ((resp[2].toInt() and 0xFF) != 2 * count) {
            inputDirty = true
            throw SensorError("Longitud de datos inesperada: ${resp[2].toInt() and 0xFF}")
        }
        val out = IntArray(count)
        for (i in 0 until count) {
            val hi = resp[3 + 2 * i].toInt()          // short con signo (big-endian)
            val lo = resp[4 + 2 * i].toInt() and 0xFF
            out[i] = (hi shl 8) or lo
        }
        return out
    }

    fun writeRegister(reg: Int, value: Int) {
        val req = Protocol.buildFrame(address, 0x06, reg, value)
        val resp = txrx(req, 8)
        check(resp, 8, 0x06)
    }

    // -- funciones de alto nivel ------------------------------------------- //
    override fun readAcc(): DoubleArray {
        val r = readRegisters(Protocol.REG_AX, 3)
        return doubleArrayOf(
            r[0] * Protocol.ACC_SCALE,
            r[1] * Protocol.ACC_SCALE,
            r[2] * Protocol.ACC_SCALE,
        )
    }

    override fun readTemperature(): Double = readRegisters(Protocol.REG_TEMP, 1)[0] / 100.0

    /** Configura SR si es distinto del actual (desbloqueo → escritura → guardar). */
    override fun ensureSamplingCode(code: Int): Boolean {
        try {
            if ((readRegisters(Protocol.REG_SR, 1)[0] and 0x0F) == code) return false
        } catch (_: SensorError) {
        }
        writeRegister(Protocol.REG_KEY, Protocol.KEY_UNLOCK)   // válido durante 10 s
        writeRegister(Protocol.REG_SR, code)
        writeRegister(Protocol.REG_SAVE, 0x0000)
        Thread.sleep(300)
        return true
    }

    /**
     * Devuelve las 1024 muestras del buffer FIFO de aceleración cruda en g (3 arrays: X, Y, Z).
     *
     * Envía el comando una sola vez y procesa el flujo de bytes recibido:
     *  - Trama "no listo" (addr 03 01 XX XX CRC CRC): espera y vuelve a pedir.
     *  - Trama de datos (addr 03 00 + 6144 bytes + CRC): se acumula hasta completarla.
     */
    override fun readFifo(fs: Double, shouldStop: () -> Boolean): Array<DoubleArray> {
        val n = Protocol.FIFO_SAMPLES
        val total = 3 + n * 6 + 2
        val capture = n / fs
        val req = Protocol.buildFrame(address, 0x03, Protocol.REG_RAWFIFO, 1)
        val tStart = System.nanoTime()
        val tLimit = tStart + ((capture * 3 + total * 10.0 / baud * 2 + 5.0) * 1e9).toLong()
        val idleLimit = (maxOf(1.5, capture * 1.5) + 0.5) * 1e9
        val resendDelay = ((capture * 1.5 + 1.0) * 1e9).toLong()
        port.drain()
        inputDirty = false

        val buf = ByteArrayOutputStream()
        var totalRx = 0
        var first = ByteArray(0)
        var lastRx: Long
        var resendAt: Long

        fun elapsedS(now: Long) = (now - tStart) / 1e9
        fun diag(msg: String, now: Long): String =
            "$msg (recibidos $totalRx bytes en ${"%.2f".format(java.util.Locale.US, elapsedS(now))} s, " +
                "$baud baud, fs=${fmtG(fs)} Hz; primeros bytes: ${Protocol.hex(first)})"

        try {
            port.write(req)
            lastRx = System.nanoTime()
            resendAt = lastRx + resendDelay
            while (true) {
                if (shouldStop()) throw AbortedException()
                val now = System.nanoTime()
                if (now > tLimit) {
                    throw SensorError(diag("Tiempo agotado esperando el FIFO", now))
                }
                val chunk = port.read(4096, 20)
                if (chunk.isNotEmpty()) {
                    buf.write(chunk)
                    totalRx += chunk.size
                    lastRx = now
                    if (first.isEmpty()) first = chunk.copyOf(minOf(8, chunk.size))
                }

                // Sincronizar con la cabecera <dirección> 03
                var arr = buf.toByteArray()
                val i = indexOfHeader(arr)
                if (i < 0) {
                    if (arr.isNotEmpty()) {
                        buf.reset()
                        buf.write(arr, arr.size - 1, 1)
                    }
                } else if (i > 0) {
                    buf.reset()
                    buf.write(arr, i, arr.size - i)
                    arr = arr.copyOfRange(i, arr.size)
                }
                if (i >= 0) {
                    if (arr.size >= 3 && (arr[2].toInt() and 0xFF) == 0x01) {   // "no listo"
                        if (arr.size >= 7) {
                            buf.reset()
                            buf.write(arr, 7, arr.size - 7)
                            resendAt = now + (maxOf(capture / 4, 0.05) * 1e9).toLong()
                        }
                    } else if (arr.size >= total) {
                        val crc = Protocol.crc16(arr, 0, total - 2)
                        val got = (arr[total - 2].toInt() and 0xFF) or
                            ((arr[total - 1].toInt() and 0xFF) shl 8)
                        if (crc != got) {
                            throw SensorError(diag("CRC incorrecto en datos FIFO", now))
                        }
                        val axes = Array(3) { DoubleArray(n) }
                        var p = 3
                        for (k in 0 until n) {
                            for (c in 0 until 3) {
                                val v = ((arr[p].toInt() shl 8) or (arr[p + 1].toInt() and 0xFF)).toShort()
                                axes[c][k] = v * Protocol.ACC_SCALE
                                p += 2
                            }
                        }
                        return axes
                    }
                }
                val curSize = buf.size()
                if (curSize == 0 && now >= resendAt) {
                    port.write(req)
                    resendAt = now + resendDelay
                    lastRx = now
                } else if (curSize > 0 && now - lastRx > idleLimit) {
                    throw SensorError(
                        diag("Datos FIFO incompletos ($curSize/$total bytes de la trama)", now)
                    )
                }
            }
        } catch (e: IOException) {
            inputDirty = true
            throw SensorError("Error del puerto serie: ${e.message}")
        } catch (e: SensorError) {
            inputDirty = true
            throw e
        } catch (e: AbortedException) {
            inputDirty = true
            throw e
        }
    }

    private fun indexOfHeader(arr: ByteArray): Int {
        val a = address and 0xFF
        for (i in 0 until arr.size - 1) {
            if ((arr[i].toInt() and 0xFF) == a && (arr[i + 1].toInt() and 0xFF) == 0x03) return i
        }
        return -1
    }
}
