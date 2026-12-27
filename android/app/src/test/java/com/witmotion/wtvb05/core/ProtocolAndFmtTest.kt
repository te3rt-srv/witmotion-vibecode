package com.witmotion.wtvb05.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class ProtocolTest {

    private fun hex(s: String): ByteArray =
        s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun crc16_knownVector() {
        // Trama clásica de ejemplo Modbus: 01 03 00 00 00 0A → CRC 0xCDC5 (C5 CD en la trama)
        val data = hex("01 03 00 00 00 0A")
        assertEquals(0xCDC5, Protocol.crc16(data))
    }

    @Test
    fun buildFrame_hasLittleEndianCrc() {
        val f = Protocol.buildFrame(0x50, 0x03, 0x34, 0x0003)
        assertEquals(8, f.size)
        assertEquals("50 03 00 34 00 03", Protocol.hex(f.copyOfRange(0, 6)))
        val crc = Protocol.crc16(f, 0, 6)
        assertEquals(crc and 0xFF, f[6].toInt() and 0xFF)
        assertEquals((crc shr 8) and 0xFF, f[7].toInt() and 0xFF)
    }

    @Test
    fun unlockFrame_matchesDatasheetValue() {
        val f = Protocol.buildFrame(0x50, 0x06, Protocol.REG_KEY, Protocol.KEY_UNLOCK)
        assertEquals("50 06 00 69 b5 88", Protocol.hex(f.copyOfRange(0, 6)))
    }

    @Test
    fun accelerationScale_is16gFullScale() {
        assertEquals(16.0, 32768 * Protocol.ACC_SCALE, 1e-12)
        assertEquals(-16.0, -32768 * Protocol.ACC_SCALE, 1e-12)
        assertEquals(8.0, 16384 * Protocol.ACC_SCALE, 1e-12)
    }

    @Test
    fun tables_haveExpectedSizes() {
        assertEquals(10, Protocol.SR_OPTIONS.size)
        assertEquals(8, Protocol.POLL_RATES.size)
        assertEquals(7, Protocol.BAUDS.size)
        assertEquals(1024, Protocol.FIFO_SAMPLES)
        // Las opciones SR van de 32 kHz a 64 Hz en el orden de la hoja de datos
        assertEquals(32000, Protocol.SR_OPTIONS.first().fs)
        assertEquals(64, Protocol.SR_OPTIONS.last().fs)
    }
}

class FmtTest {

    @Test
    fun fmtG_typicalValues() {
        assertEquals("0", fmtG(0.0))
        assertEquals("10", fmtG(10.0))
        assertEquals("0.256", fmtG(0.256))
        assertEquals("123.457", fmtG(123.4567))
        assertEquals("123456", fmtG(123456.0))
        assertEquals("1e6", fmtG(1.0e6))
        assertEquals("-1.5", fmtG(-1.5))
        assertEquals("1.23457e-5", fmtG(1.234567e-5))
        assertEquals("nan", fmtG(Double.NaN))
        assertEquals("inf", fmtG(Double.POSITIVE_INFINITY))
    }

    @Test
    fun fmtTick_avoidsNegativeZero() {
        assertEquals("0", fmtTick(-0.0))
        assertEquals("50", fmtTick(50.0))
        assertEquals("0.25", fmtTick(0.25))
    }

    @Test
    fun fixed6_matchesPrintf() {
        assertEquals("1.500000", fixed6(1.5))
        assertEquals("0.100000", fixed6(0.1))
        assertEquals("-2.000000", fixed6(-2.0))
        assertEquals("0.000000", fixed6(0.0))
        assertEquals("123.456789", fixed6(123.456789))
        assertEquals("-0.000001", fixed6(-0.000001))
        assertEquals("nan", fixed6(Double.NaN))
    }

    @Test
    fun fixed6_negativeValuesRoundingToZeroKeepSign() {
        // Compatible con printf("%.6f") de C/numpy: -0.0 y negativos muy pequeños → "-0.000000"
        assertEquals("-0.000000", fixed6(-0.0))
        assertEquals("-0.000000", fixed6(-4.0e-7))
        assertEquals("-0.000000", fixed6(-1.0e-12))
        assertEquals("0.000000", fixed6(4.0e-7))
        assertEquals("0.000000", fixed6(0.0))
    }

    @Test
    fun csv_writeHeaderAndRows() {
        val out = ByteArrayOutputStream()
        Csv.write(
            out, "tiempo_s,ax_g,ay_g,az_g",
            listOf(doubleArrayOf(0.0, 0.5), doubleArrayOf(1.0, -2.25), doubleArrayOf(0.25, 0.0), doubleArrayOf(-1.0, 3.5)),
        )
        val lines = out.toString("UTF-8").trimEnd('\n').split("\n")
        assertEquals("tiempo_s,ax_g,ay_g,az_g", lines[0])
        assertEquals("0.000000,1.000000,0.250000,-1.000000", lines[1])
        assertEquals("0.500000,-2.250000,0.000000,3.500000", lines[2])
        assertEquals(3, lines.size)
        assertTrue(out.toString("UTF-8").endsWith("\n"))
    }

    @Test
    fun growBuffer_appendAndColumns() {
        val b = GrowBuffer(4, cap = 2)
        // Fuerza varios crecimientos de capacidad
        val rows = 1000
        val flat = DoubleArray(rows * 4) { it.toDouble() }
        b.append(flat)
        assertEquals(rows, b.rows)
        val col0 = b.column(0)
        val col3 = b.column(3)
        assertEquals(rows, col0.size)
        assertEquals(0.0, col0[0], 0.0)
        assertEquals(3.0 + 4.0 * 999, col3[999], 0.0)
        assertEquals(3.0 + 4.0 * 10, b[10, 3], 0.0)
        val sub = b.column(2, 5, 8)
        assertEquals(listOf(2.0 + 20, 2.0 + 24, 2.0 + 28), sub.toList())
        b.clear()
        assertEquals(0, b.rows)
    }
}
