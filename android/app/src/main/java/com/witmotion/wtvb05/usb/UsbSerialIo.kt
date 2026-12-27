package com.witmotion.wtvb05.usb

import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.witmotion.wtvb05.core.SerialPortIo
import java.io.IOException

/** Puerto serie USB (usb-serial-for-android) adaptado a [SerialPortIo]. */
class UsbSerialIo(
    manager: UsbManager,
    private val port: UsbSerialPort,
    override val baud: Int,
) : SerialPortIo {

    init {
        try {
            val connection = manager.openDevice(port.device)
                ?: throw IOException("No se pudo abrir el dispositivo USB (¿permiso denegado?)")
            try {
                port.open(connection)
                port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                try {
                    port.setDTR(true)
                } catch (_: Exception) {
                }
                try {
                    port.setRTS(true)
                } catch (_: Exception) {
                }
            } catch (e: Exception) {
                try {
                    port.close()
                } catch (_: Exception) {
                }
                try {
                    connection.close()
                } catch (_: Exception) {
                }
                throw if (e is IOException) e else IOException(e.message ?: e.toString())
            }
        } catch (e: SecurityException) {
            throw IOException("Sin permiso para usar el dispositivo USB: ${e.message}")
        }
    }

    // Excedente de una lectura mayor que maxLen (algunos drivers exigen buffers grandes).
    private var pending = ByteArray(0)
    private var pendingPos = 0

    override fun write(data: ByteArray) {
        port.write(data, 1000)
    }

    override fun read(maxLen: Int, timeoutMs: Int): ByteArray {
        if (maxLen <= 0) return ByteArray(0)
        val avail = pending.size - pendingPos
        if (avail > 0) {
            val n = minOf(avail, maxLen)
            val out = pending.copyOfRange(pendingPos, pendingPos + n)
            pendingPos += n
            if (pendingPos >= pending.size) {
                pending = ByteArray(0)
                pendingPos = 0
            }
            return out
        }
        // IMPORTANTE: nunca pasar timeout == 0 al driver. En usb-serial-for-android
        // CommonUsbSerialPort/FTDI interpretan 0 como espera infinita en requestWait(),
        // y FTDI además exige un buffer de más de 2 bytes (se usa un mínimo de 64).
        val buf = ByteArray(maxOf(maxLen, 64))
        val n = port.read(buf, maxOf(timeoutMs, 1))
        if (n <= 0) return ByteArray(0)
        if (n <= maxLen) return buf.copyOf(n)
        pending = buf.copyOf(n)
        pendingPos = maxLen
        return buf.copyOf(maxLen)
    }

    override fun resetInput() {
        pending = ByteArray(0)
        pendingPos = 0
        // Vía rápida y sin bloqueo en los drivers que soportan purga de hardware
        // (CP21xx, FTDI, PL2303...). En CH34x y CDC-ACM lanza UnsupportedOperationException.
        val purged = try {
            port.purgeHwBuffers(true, false)
            true
        } catch (_: Exception) {
            false
        }
        if (purged) return
        // Fallback para drivers sin purga: lecturas con timeout corto y positivo (nunca 0).
        val dummy = ByteArray(512)
        try {
            var guard = 0
            while (guard++ < 32) {
                val n = port.read(dummy, 5)
                if (n <= 0) break
            }
        } catch (_: Exception) {
        }
    }

    override fun drain(maxSeconds: Double) {
        pending = ByteArray(0)
        pendingPos = 0
        try {
            try {
                port.purgeHwBuffers(true, false)
            } catch (_: Exception) {
            }
            val dummy = ByteArray(4096)
            val deadline = System.nanoTime() + (maxSeconds * 1e9).toLong()
            while (System.nanoTime() < deadline) {
                val n = port.read(dummy, 20)
                if (n <= 0) break
            }
        } catch (_: Exception) {
        }
    }

    override fun close() {
        pending = ByteArray(0)
        pendingPos = 0
        try {
            port.close()
        } catch (_: Exception) {
        }
    }
}

/** Dispositivo USB serie detectado, para mostrarlo en la interfaz. */
data class UsbDeviceEntry(
    val deviceName: String,
    val label: String,
    val chip: String,
    val vendorId: Int,
    val productId: Int,
)

object UsbDevices {

    fun chipName(driver: UsbSerialDriver): String {
        val simple = driver.javaClass.simpleName.removeSuffix("Driver")
        return when (simple) {
            "Ch34x" -> "CH340/CH341"
            "Cp21xx" -> "CP210x"
            "Ftdi" -> "FTDI"
            "Pl2303" -> "PL2303"
            "CdcAcm", "CdcAcmSequential" -> "CDC-ACM"
            "GsmModem" -> "Módem GSM"
            "ChromeCcd" -> "Chrome CCD"
            else -> simple
        }
    }

    fun list(manager: UsbManager): List<UsbDeviceEntry> {
        val drivers = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(manager)
        } catch (_: Exception) {
            emptyList()
        }
        return drivers.map { d ->
            val chip = chipName(d)
            val vid = d.device.vendorId
            val pid = d.device.productId
            UsbDeviceEntry(
                deviceName = d.device.deviceName,
                label = String.format("%s (%04x:%04x)", chip, vid, pid),
                chip = chip,
                vendorId = vid,
                productId = pid,
            )
        }
    }
}
