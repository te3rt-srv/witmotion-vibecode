package com.witmotion.wtvb05.core

/** Constantes y utilidades Modbus RTU del sensor WTVB05 (hoja de datos V260519). */
object Protocol {
    const val REG_SAVE = 0x00
    const val REG_SR = 0x29          // frecuencia de muestreo interna
    const val REG_RAWFIFO = 0x2C     // FIFO de aceleración cruda (1024 muestras)
    const val REG_AX = 0x34          // AX, AY, AZ = 0x34..0x36
    const val REG_TEMP = 0x40
    const val REG_KEY = 0x69
    const val KEY_UNLOCK = 0xB588
    const val ACC_SCALE = 16.0 / 32768.0     // g por LSB (rango ±16 g)
    const val FIFO_SAMPLES = 1024

    const val LIVE_WINDOW_S = 10.0
    const val AXIS_X_COLOR = 0xFFD62728.toInt()
    const val AXIS_Y_COLOR = 0xFF2CA02C.toInt()
    const val AXIS_Z_COLOR = 0xFF1F77B4.toInt()

    data class SrOption(val code: Int, val fs: Int, val label: String)

    /** (código SR, frecuencia de muestreo [Hz], texto) */
    val SR_OPTIONS = listOf(
        SrOption(0x00, 32000, "32 kHz  (128 Hz – 16 kHz)"),
        SrOption(0x01, 16000, "16 kHz  (64 Hz – 8 kHz)"),
        SrOption(0x02, 8000, "8 kHz  (32 Hz – 4 kHz)"),
        SrOption(0x03, 4000, "4 kHz  (16 Hz – 2 kHz)"),
        SrOption(0x04, 2000, "2 kHz  (8 Hz – 1 kHz)"),
        SrOption(0x05, 1000, "1 kHz  (4 Hz – 512 Hz)"),
        SrOption(0x06, 512, "512 Hz  (2 Hz – 256 Hz)"),
        SrOption(0x07, 256, "256 Hz  (1 Hz – 128 Hz)"),
        SrOption(0x08, 128, "128 Hz  (1 Hz – 64 Hz)"),
        SrOption(0x09, 64, "64 Hz  (0,1 Hz – 32 Hz)"),
    )

    /** Hz (el sensor entrega 1–200 Hz) */
    val POLL_RATES = intArrayOf(1, 2, 5, 10, 20, 50, 100, 200)

    val BAUDS = intArrayOf(4800, 9600, 19200, 38400, 57600, 115200, 230400)

    private val CRC_TABLE = IntArray(256) { i ->
        var c = i
        repeat(8) {
            c = if ((c and 1) != 0) (c ushr 1) xor 0xA001 else c ushr 1
        }
        c
    }

    fun crc16(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            crc = (crc ushr 8) xor CRC_TABLE[(crc xor data[i].toInt()) and 0xFF]
        }
        return crc
    }

    /** Trama Modbus RTU con CRC (byte bajo primero). */
    fun buildFrame(addr: Int, func: Int, reg: Int, value: Int): ByteArray {
        val frame = ByteArray(8)
        frame[0] = (addr and 0xFF).toByte()
        frame[1] = (func and 0xFF).toByte()
        frame[2] = ((reg ushr 8) and 0xFF).toByte()
        frame[3] = (reg and 0xFF).toByte()
        frame[4] = ((value ushr 8) and 0xFF).toByte()
        frame[5] = (value and 0xFF).toByte()
        val crc = crc16(frame, 0, 6)
        frame[6] = (crc and 0xFF).toByte()
        frame[7] = ((crc ushr 8) and 0xFF).toByte()
        return frame
    }

    fun hex(data: ByteArray): String = data.joinToString(" ") { String.format("%02x", it.toInt() and 0xFF) }
}
