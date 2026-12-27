package com.witmotion.wtvb05.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.ArrayDeque

/** Puerto serie simulado: cada escritura consume la siguiente respuesta programada. */
class FakePort(
    override val baud: Int,
    responses: List<ByteArray> = emptyList(),
    var chunkSize: Int = 64,
) : SerialPortIo {
    val writes = ArrayList<ByteArray>()
    private val queue = ArrayDeque<ByteArray>()
    private var current: ByteArray = ByteArray(0)
    private var pos = 0
    var closed = false
    var failWritesWith: IOException? = null
    var resetInputs = 0

    init {
        for (r in responses) queue.addLast(r)
    }

    fun enqueue(vararg r: ByteArray) {
        for (x in r) queue.addLast(x)
    }

    override fun write(data: ByteArray) {
        writes.add(data.copyOf())
        failWritesWith?.let { throw it }
        current = if (queue.isNotEmpty()) queue.removeFirst() else ByteArray(0)
        pos = 0
    }

    override fun read(maxLen: Int, timeoutMs: Int): ByteArray {
        if (pos >= current.size) return ByteArray(0)
        val n = minOf(maxLen, maxOf(chunkSize, 1), current.size - pos)
        val out = current.copyOfRange(pos, pos + n)
        pos += n
        return out
    }

    override fun resetInput() {
        resetInputs++
    }
    override fun drain(maxSeconds: Double) {}
    override fun close() {
        closed = true
    }
}

object TestFrames {
    const val ADDR = 0x50

    fun crcFrame(vararg body: Int): ByteArray {
        val b = ByteArray(body.size) { body[it].toByte() }
        val crc = Protocol.crc16(b)
        return b + byteArrayOf((crc and 0xFF).toByte(), ((crc ushr 8) and 0xFF).toByte())
    }

    /** Respuesta de lectura de registros (función 0x03). */
    fun readRegsResponse(vararg regs: Int, addr: Int = ADDR): ByteArray {
        val body = ArrayList<Int>()
        body.add(addr)
        body.add(0x03)
        body.add(2 * regs.size)
        for (r in regs) {
            body.add((r shr 8) and 0xFF)
            body.add(r and 0xFF)
        }
        return crcFrame(*body.toIntArray())
    }

    /** Eco de escritura de un registro (función 0x06). */
    fun writeEcho(reg: Int, value: Int, addr: Int = ADDR): ByteArray =
        Protocol.buildFrame(addr, 0x06, reg, value)

    fun exceptionResponse(func: Int, code: Int, addr: Int = ADDR): ByteArray =
        crcFrame(addr, func or 0x80, code)

    /** Trama "FIFO no listo": addr 03 01 XX XX CRC CRC (7 bytes). */
    fun fifoNotReady(addr: Int = ADDR): ByteArray = crcFrame(addr, 0x03, 0x01, 0x00, 0x00)

    /** Trama FIFO completa con 1024 muestras; [values] = intercalado x,y,z por muestra. */
    fun fifoData(values: ShortArray, addr: Int = ADDR, corruptCrc: Boolean = false): ByteArray {
        val n = Protocol.FIFO_SAMPLES
        require(values.size == n * 3)
        val data = ByteArray(1 + n * 6)
        data[0] = 0x00
        var p = 1
        for (v in values) {
            val i = v.toInt()
            data[p++] = ((i shr 8) and 0xFF).toByte()
            data[p++] = (i and 0xFF).toByte()
        }
        val body = ByteArray(2 + data.size)
        body[0] = addr.toByte()
        body[1] = 0x03
        System.arraycopy(data, 0, body, 2, data.size)
        val crc = Protocol.crc16(body)
        val lo = (crc and 0xFF).toByte()
        val hi = ((crc ushr 8) and 0xFF).toByte()
        return body + byteArrayOf(if (corruptCrc) (lo.toInt() xor 0xFF).toByte() else lo, hi)
    }
}

class ModbusSensorTest {

    private fun assertSensorError(expectedFragment: String, block: () -> Unit) {
        try {
            block()
            fail("Se esperaba SensorError con «$expectedFragment»")
        } catch (e: SensorError) {
            val msg = e.message ?: ""
            assertTrue("Mensaje inesperado: $msg", msg.contains(expectedFragment))
        }
    }

    @Test
    fun readAcc_buildsRequestAndConvertsRegisters() {
        val port = FakePort(9600, listOf(TestFrames.readRegsResponse(16384, -16384, 0)))
        val s = ModbusSensor(port, 9600, 0x50)
        val acc = s.readAcc()
        assertArrayEquals(doubleArrayOf(8.0, -8.0, 0.0), acc, 1e-12)
        assertEquals(1, port.writes.size)
        assertEquals("50 03 00 34 00 03", Protocol.hex(port.writes[0].copyOfRange(0, 6)))
        val crc = Protocol.crc16(port.writes[0], 0, 6)
        assertEquals(crc and 0xFF, port.writes[0][6].toInt() and 0xFF)
        assertEquals((crc shr 8) and 0xFF, port.writes[0][7].toInt() and 0xFF)
        assertEquals(9600, s.baud)
    }

    @Test
    fun readAcc_handlesByteByByteResponse() {
        val port = FakePort(115200, listOf(TestFrames.readRegsResponse(100, -200, 300)), chunkSize = 1)
        val s = ModbusSensor(port, 115200, 0x50)
        val acc = s.readAcc()
        assertEquals(100 * Protocol.ACC_SCALE, acc[0], 1e-15)
        assertEquals(-200 * Protocol.ACC_SCALE, acc[1], 1e-15)
        assertEquals(300 * Protocol.ACC_SCALE, acc[2], 1e-15)
    }

    @Test
    fun resetInput_isLazy_afterErrorsOrIncompleteResponsesOnly() {
        val port = FakePort(
            9600,
            listOf(
                TestFrames.readRegsResponse(1, 2, 3),
                TestFrames.readRegsResponse(4, 5, 6),
            ),
        )
        val s = ModbusSensor(port, 9600, 0x50)
        s.readAcc()
        s.readAcc()
        assertEquals("No se vacía la entrada en peticiones correctas", 0, port.resetInputs)

        // Respuesta incompleta: marca la entrada como sucia; la siguiente petición la vacía una vez.
        val port2 = FakePort(
            9600,
            listOf(
                byteArrayOf(0x50, 0x03, 0x06, 0x00),
                TestFrames.readRegsResponse(7, 8, 9),
                TestFrames.readRegsResponse(10, 11, 12),
            ),
        )
        val s2 = ModbusSensor(port2, 9600, 0x50)
        assertSensorError("incompleta") { s2.readAcc() }
        assertEquals("El fallo no vacía inmediatamente", 0, port2.resetInputs)
        val acc = s2.readAcc()
        assertEquals(1, port2.resetInputs)
        assertArrayEquals(
            doubleArrayOf(7 * Protocol.ACC_SCALE, 8 * Protocol.ACC_SCALE, 9 * Protocol.ACC_SCALE),
            acc,
            1e-15,
        )
        s2.readAcc()
        assertEquals("Sólo se vacía una vez tras el fallo", 1, port2.resetInputs)
    }

    @Test
    fun readTemperature_dividesBy100() {
        val port = FakePort(9600, listOf(TestFrames.readRegsResponse(3050)))
        val s = ModbusSensor(port, 9600, 0x50)
        assertEquals(30.5, s.readTemperature(), 1e-12)
        assertEquals("50 03 00 40 00 01", Protocol.hex(port.writes[0].copyOfRange(0, 6)))
    }

    @Test
    fun negativeTemperature_isSignedShort() {
        val port = FakePort(9600, listOf(TestFrames.readRegsResponse(-1234)))
        val s = ModbusSensor(port, 9600, 0x50)
        assertEquals(-12.34, s.readTemperature(), 1e-12)
    }

    @Test
    fun errors_noResponse_incomplete_exception_crc() {
        val s1 = ModbusSensor(FakePort(9600, emptyList()), 9600, 0x50)
        assertSensorError("Sin respuesta") { s1.readAcc() }

        // Respuesta truncada: sólo cabecera + 2 bytes de datos y sin CRC completo → incompleta o CRC
        val short = byteArrayOf(0x50, 0x03, 0x06, 0x00, 0x01)
        val s2 = ModbusSensor(FakePort(9600, listOf(short)), 9600, 0x50)
        assertSensorError("incompleta") { s2.readAcc() }

        val s3 = ModbusSensor(FakePort(9600, listOf(TestFrames.exceptionResponse(0x03, 0x02))), 9600, 0x50)
        assertSensorError("excepción Modbus 0x02") { s3.readAcc() }

        val badCrc = TestFrames.readRegsResponse(1, 2, 3).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x55).toByte() }
        val s4 = ModbusSensor(FakePort(9600, listOf(badCrc)), 9600, 0x50)
        assertSensorError("CRC incorrecto") { s4.readAcc() }

        // Dirección distinta de la esperada
        val wrongAddr = TestFrames.readRegsResponse(1, 2, 3, addr = 0x51)
        val s5 = ModbusSensor(FakePort(9600, listOf(wrongAddr)), 9600, 0x50)
        assertSensorError("Respuesta inesperada") { s5.readAcc() }
    }

    @Test
    fun ioError_isWrappedInSensorError() {
        val port = FakePort(9600)
        port.failWritesWith = IOException("dispositivo desconectado")
        val s = ModbusSensor(port, 9600, 0x50)
        assertSensorError("Error del puerto serie: dispositivo desconectado") { s.readAcc() }
    }

    @Test
    fun close_closesPort() {
        val port = FakePort(9600)
        val s = ModbusSensor(port, 9600, 0x50)
        assertFalse(port.closed)
        s.close()
        assertTrue(port.closed)
    }

    @Test
    fun ensureSamplingCode_skipsWritesWhenAlreadySet() {
        val port = FakePort(9600, listOf(TestFrames.readRegsResponse(0x03)))
        val s = ModbusSensor(port, 9600, 0x50)
        assertFalse(s.ensureSamplingCode(0x03))
        assertEquals(1, port.writes.size)
        assertEquals("50 03 00 29 00 01", Protocol.hex(port.writes[0].copyOfRange(0, 6)))
    }

    @Test
    fun ensureSamplingCode_unlocksWritesAndSaves() {
        val port = FakePort(
            9600,
            listOf(
                TestFrames.readRegsResponse(0x04),
                TestFrames.writeEcho(Protocol.REG_KEY, Protocol.KEY_UNLOCK),
                TestFrames.writeEcho(Protocol.REG_SR, 0x03),
                TestFrames.writeEcho(Protocol.REG_SAVE, 0x0000),
            ),
        )
        val s = ModbusSensor(port, 9600, 0x50)
        assertTrue(s.ensureSamplingCode(0x03))
        assertEquals(4, port.writes.size)
        assertEquals("50 06 00 69 b5 88", Protocol.hex(port.writes[1].copyOfRange(0, 6)))
        assertEquals("50 06 00 29 00 03", Protocol.hex(port.writes[2].copyOfRange(0, 6)))
        assertEquals("50 06 00 00 00 00", Protocol.hex(port.writes[3].copyOfRange(0, 6)))
    }

    @Test
    fun ensureSamplingCode_writesEvenIfReadingSrFails() {
        val port = FakePort(
            9600,
            listOf(
                ByteArray(0),                                     // la lectura de SR no obtiene respuesta
                TestFrames.writeEcho(Protocol.REG_KEY, Protocol.KEY_UNLOCK),
                TestFrames.writeEcho(Protocol.REG_SR, 0x05),
                TestFrames.writeEcho(Protocol.REG_SAVE, 0x0000),
            ),
        )
        val s = ModbusSensor(port, 9600, 0x50)
        assertTrue(s.ensureSamplingCode(0x05))
        assertEquals(4, port.writes.size)
    }

    // -- FIFO ---------------------------------------------------------------- //

    private fun fifoSamples(): ShortArray {
        val n = Protocol.FIFO_SAMPLES
        val v = ShortArray(n * 3)
        for (i in 0 until n) {
            v[i * 3] = (i - 512).toShort()
            v[i * 3 + 1] = (-i).toShort()
            v[i * 3 + 2] = (100 + i % 7).toShort()
        }
        return v
    }

    @Test
    fun readFifo_parsesFullFrame() {
        val values = fifoSamples()
        val frame = TestFrames.fifoData(values)
        assertEquals(3 + 1024 * 6 + 2, frame.size)
        val port = FakePort(230400, listOf(frame), chunkSize = 4096)
        val s = ModbusSensor(port, 230400, 0x50)
        val axes = s.readFifo(32000.0) { false }
        assertEquals(3, axes.size)
        for (k in 0 until 3) assertEquals(Protocol.FIFO_SAMPLES, axes[k].size)
        for (i in intArrayOf(0, 1, 511, 512, 1023)) {
            assertEquals(values[i * 3] * Protocol.ACC_SCALE, axes[0][i], 1e-15)
            assertEquals(values[i * 3 + 1] * Protocol.ACC_SCALE, axes[1][i], 1e-15)
            assertEquals(values[i * 3 + 2] * Protocol.ACC_SCALE, axes[2][i], 1e-15)
        }
        assertEquals(1, port.writes.size)
        assertEquals("50 03 00 2c 00 01", Protocol.hex(port.writes[0].copyOfRange(0, 6)))
    }

    @Test
    fun readFifo_handlesNotReadyThenData() {
        val values = fifoSamples()
        val port = FakePort(
            115200,
            listOf(TestFrames.fifoNotReady(), TestFrames.fifoData(values)),
            chunkSize = 300,
        )
        val s = ModbusSensor(port, 115200, 0x50)
        val axes = s.readFifo(32000.0) { false }
        assertEquals(values[0] * Protocol.ACC_SCALE, axes[0][0], 1e-15)
        assertEquals(values[1023 * 3 + 2] * Protocol.ACC_SCALE, axes[2][1023], 1e-15)
        // Se pidió el FIFO dos veces (la primera respondió "no listo")
        assertEquals(2, port.writes.size)
        assertArrayEquals(port.writes[0], port.writes[1])
    }

    @Test
    fun readFifo_ignoresNoiseBeforeHeader() {
        val values = fifoSamples()
        val frame = TestFrames.fifoData(values)
        val noisy = byteArrayOf(0x00, 0x11, 0x22, 0x33) + frame
        val port = FakePort(230400, listOf(noisy), chunkSize = 4096)
        val s = ModbusSensor(port, 230400, 0x50)
        val axes = s.readFifo(32000.0) { false }
        assertEquals(values[1 * 3] * Protocol.ACC_SCALE, axes[0][1], 1e-15)
    }

    @Test
    fun readFifo_badCrcRaisesSensorError() {
        val frame = TestFrames.fifoData(fifoSamples(), corruptCrc = true)
        val port = FakePort(230400, listOf(frame), chunkSize = 4096)
        val s = ModbusSensor(port, 230400, 0x50)
        assertSensorError("CRC incorrecto en datos FIFO") { s.readFifo(32000.0) { false } }
    }

    @Test
    fun readFifo_stopRequestRaisesAborted() {
        val port = FakePort(230400, listOf(TestFrames.fifoNotReady()), chunkSize = 4096)
        val s = ModbusSensor(port, 230400, 0x50)
        try {
            s.readFifo(32000.0) { true }
            fail("Se esperaba AbortedException")
        } catch (_: AbortedException) {
            // correcto
        }
    }
}

class AcquisitionTest {

    private class ScriptedSensor(
        override val baud: Int? = 9600,
        private val acc: (Int) -> DoubleArray = { doubleArrayOf(1.0, 2.0, 3.0) },
        private val fifoResult: () -> Array<DoubleArray> = { Array(3) { DoubleArray(10) } },
        private val temp: Double = 25.0,
    ) : Sensor {
        var failAfter = Int.MAX_VALUE
        var fifoCalls = 0
        var ensuredCode: Int? = null
        var reads = 0

        override fun readAcc(): DoubleArray {
            val i = reads++
            if (i >= failAfter) throw SensorError("timeout simulado")
            return acc(i)
        }

        override fun readTemperature(): Double = temp
        override fun ensureSamplingCode(code: Int): Boolean {
            ensuredCode = code
            return true
        }

        override fun readFifo(fs: Double, shouldStop: () -> Boolean): Array<DoubleArray> {
            fifoCalls++
            return fifoResult()
        }

        override fun close() {}
    }

    private class Collect : AcquisitionCallbacks {
        val rows = ArrayList<DoubleArray>()
        val chunks = ArrayList<Int>()
        val progress = ArrayList<Double>()
        override fun onChunk(chunk: Chunk) {
            chunks.add(chunk.rows)
            for (i in 0 until chunk.rows) {
                rows.add(doubleArrayOf(chunk.data[i * 4], chunk.data[i * 4 + 1], chunk.data[i * 4 + 2], chunk.data[i * 4 + 3]))
            }
        }

        override fun onProgress(elapsed: Double) {
            progress.add(elapsed)
        }
    }

    @Test
    fun runPoll_collectsSamplesAndReportsProgress() {
        val sensor = ScriptedSensor(acc = { i -> doubleArrayOf(i.toDouble(), -i.toDouble(), 0.5) })
        val cb = Collect()
        val fs = 100.0
        val duration = 0.25
        val msg = Acquisition.runPoll(sensor, fs, duration, realtime = true, isStopped = { false }, cb = cb)
        assertEquals("", msg)
        // ~25 muestras (se permite margen por la temporización real del sistema)
        assertTrue("filas=${cb.rows.size}", cb.rows.size in 15..45)
        assertEquals(sensor.reads, cb.rows.size)
        assertEquals(cb.rows.size, cb.chunks.sum())
        assertTrue(cb.chunks.size >= 2)          // en tiempo real se emiten bloques cada ~50 ms
        assertTrue(cb.progress.isNotEmpty())
        var prevT = Double.NEGATIVE_INFINITY
        for (i in cb.rows.indices) {
            val r = cb.rows[i]
            assertTrue(r[0] > prevT)
            prevT = r[0]
            assertTrue("t=${r[0]} (fila $i de ${cb.rows.size}, duración $duration)", r[0] >= 0.0 && r[0] <= duration + 0.05)
            assertEquals(i.toDouble(), r[1], 0.0)
            assertEquals(-i.toDouble(), r[2], 0.0)
            assertEquals(0.5, r[3], 0.0)
        }
    }

    @Test
    fun runPoll_withoutRealtime_emitsFewChunks() {
        val sensor = ScriptedSensor()
        val cb = Collect()
        val msg = Acquisition.runPoll(sensor, 100.0, 0.15, realtime = false, isStopped = { false }, cb = cb)
        assertEquals("", msg)
        assertTrue(cb.rows.size in 8..25)
        assertEquals(1, cb.chunks.size)           // un único bloque al terminar
        assertEquals(cb.rows.size, cb.chunks[0])
    }

    @Test
    fun runPoll_stopFlagEndsEarly() {
        val sensor = ScriptedSensor()
        val cb = Collect()
        var stop = false
        // Se detiene tras la primera lectura
        val wrapped = object : Sensor by sensor {
            override fun readAcc(): DoubleArray {
                stop = true
                return sensor.readAcc()
            }
        }
        val msg = Acquisition.runPoll(wrapped, 100.0, 10.0, realtime = true, isStopped = { stop }, cb = cb)
        assertTrue(msg.startsWith("Medición detenida por el usuario"))
        assertTrue(cb.rows.size <= 2)
    }

    @Test
    fun runPoll_reportsLostReadsAndFailsAfterTenConsecutive() {
        // Falla 2 lecturas y luego se recupera: se informa "2 lecturas fallidas"
        val sensor = ScriptedSensor()
        val originalAcc = sensor::readAcc
        var count = 0
        val flaky = object : Sensor by sensor {
            override fun readAcc(): DoubleArray {
                if (count++ in 3..4) throw SensorError("fallo puntual")
                return originalAcc()
            }
        }
        val cb = Collect()
        val msg = Acquisition.runPoll(flaky, 200.0, 0.15, realtime = true, isStopped = { false }, cb = cb)
        assertTrue("msg=$msg", msg.contains("2 lecturas fallidas"))
        assertTrue(cb.rows.isNotEmpty())

        // 10 fallos consecutivos → SensorError
        val dead = ScriptedSensor().apply { failAfter = 0 }
        try {
            Acquisition.runPoll(dead, 200.0, 5.0, realtime = true, isStopped = { false }, cb = Collect())
            fail("Se esperaba SensorError")
        } catch (e: SensorError) {
            assertTrue(e.message!!.contains("Se perdió la comunicación con el sensor"))
        }
    }

    @Test
    fun run_dispatchesToFifoAndBuildsTimeColumn() {
        val n = Protocol.FIFO_SAMPLES
        val x = DoubleArray(n) { it * 1e-3 }
        val y = DoubleArray(n) { -it * 1e-3 }
        val z = DoubleArray(n) { 1.0 }
        val sensor = ScriptedSensor(fifoResult = { arrayOf(x, y, z) })
        val cb = Collect()
        val fs = 4000.0
        val msg = Acquisition.run(sensor, MeasMode.FIFO, fs, duration = n / fs, realtime = false, srCode = 0x03, isStopped = { false }, cb = cb)
        assertEquals("", msg)
        assertEquals(0x03, sensor.ensuredCode)
        assertEquals(1, sensor.fifoCalls)
        assertEquals(1, cb.chunks.size)
        assertEquals(n, cb.rows.size)
        assertEquals(n, cb.rows.size)
        for (i in intArrayOf(0, 1, 500, 1023)) {
            val r = cb.rows[i]
            assertEquals(i / fs, r[0], 0.0)
            assertEquals(x[i], r[1], 0.0)
            assertEquals(y[i], r[2], 0.0)
            assertEquals(1.0, r[3], 0.0)
        }
    }

    @Test
    fun runFifo_retriesAndEventuallySucceeds() {
        var calls = 0
        val sensor = ScriptedSensor(fifoResult = {
            if (calls++ < 2) throw SensorError("aún no listo") else Array(3) { DoubleArray(4) { 1.0 } }
        })
        val cb = Collect()
        val msg = Acquisition.runFifo(sensor, 1000.0, 0x01, { false }, cb)
        assertEquals("", msg)
        assertEquals(3, sensor.fifoCalls)
        assertEquals(4, cb.rows.size)
    }

    @Test
    fun runFifo_failsAfterThreeAttemptsWithDetails() {
        val sensor = ScriptedSensor(fifoResult = { throw SensorError("sin datos") })
        try {
            Acquisition.runFifo(sensor, 1000.0, 0x01, { false }, Collect())
            fail("Se esperaba SensorError")
        } catch (e: SensorError) {
            val m = e.message!!
            assertTrue(m.contains("Intento 1: sin datos"))
            assertTrue(m.contains("Intento 2: sin datos"))
            assertTrue(m.contains("Intento 3: sin datos"))
        }
        assertEquals(3, sensor.fifoCalls)
    }

    @Test
    fun runFifo_abortPropagates() {
        val sensor = ScriptedSensor(fifoResult = { throw AbortedException() })
        try {
            Acquisition.runFifo(sensor, 1000.0, 0x01, { false }, Collect())
            fail("Se esperaba AbortedException")
        } catch (_: AbortedException) {
        }
        assertEquals(1, sensor.fifoCalls)        // abortar no reintenta
    }
}
