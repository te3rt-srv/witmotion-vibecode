package com.witmotion.wtvb05.session

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.witmotion.wtvb05.core.AbortedException
import com.witmotion.wtvb05.core.Acquisition
import com.witmotion.wtvb05.core.AcquisitionCallbacks
import com.witmotion.wtvb05.core.Analysis
import com.witmotion.wtvb05.core.Chunk
import com.witmotion.wtvb05.core.Csv
import com.witmotion.wtvb05.core.GrowBuffer
import com.witmotion.wtvb05.core.MeasMode
import com.witmotion.wtvb05.core.ModbusSensor
import com.witmotion.wtvb05.core.Protocol
import com.witmotion.wtvb05.core.Sensor
import com.witmotion.wtvb05.core.SensorError
import com.witmotion.wtvb05.core.SimulatedSensor
import com.witmotion.wtvb05.core.SpectrumResult
import com.witmotion.wtvb05.core.WindowType
import com.witmotion.wtvb05.core.fmtG
import com.witmotion.wtvb05.service.MeasurementService
import com.witmotion.wtvb05.usb.UsbSerialIo
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

interface SessionListener {
    fun onConnectionChanged() {}
    fun onMeasurementStateChanged() {}
    fun onLiveData() {}
    fun onSpectrumChanged() {}
    fun onUsbDevicesChanged() {}
}

private fun parseMode(name: String?): MeasMode =
    MeasMode.values().firstOrNull { it.name == name } ?: MeasMode.POLL

private fun parseWindow(name: String?): WindowType =
    WindowType.values().firstOrNull { it.name == name } ?: WindowType.HANN

/** Estado compartido de la aplicación: conexión, adquisición, análisis y exportación. */
class WtvbSession(private val app: Application) {

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<SessionListener>()
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as UsbManager
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var closed = false

    fun addListener(l: SessionListener) {
        listeners.add(l)
    }

    fun removeListener(l: SessionListener) {
        listeners.remove(l)
    }

    // ------------------------------------------------------------------ #
    // Configuración de la interfaz (persistida en SharedPreferences)
    // ------------------------------------------------------------------ #
    var cfgDeviceName: String? = prefs.getString(KEY_DEVICE, null)
        set(v) {
            field = v
            prefs.edit().putString(KEY_DEVICE, v).apply()
        }

    var cfgBaud: Int = prefs.getInt(KEY_BAUD, 9600)
        set(v) {
            field = v
            prefs.edit().putInt(KEY_BAUD, v).apply()
        }

    var cfgAddr: Int = prefs.getInt(KEY_ADDR, 0x50).coerceIn(1, 0x7F)
        set(v) {
            field = v
            prefs.edit().putInt(KEY_ADDR, v).apply()
        }

    var cfgMode: MeasMode = parseMode(prefs.getString(KEY_MODE, null))
        set(v) {
            field = v
            prefs.edit().putString(KEY_MODE, v.name).apply()
        }

    var cfgPollRateIndex: Int = prefs.getInt(KEY_POLL_RATE, 4)
        .coerceIn(0, Protocol.POLL_RATES.size - 1)
        set(v) {
            val c = v.coerceIn(0, Protocol.POLL_RATES.size - 1)
            field = c
            prefs.edit().putInt(KEY_POLL_RATE, c).apply()
        }

    var cfgFifoIndex: Int = prefs.getInt(KEY_FIFO_INDEX, 3)
        .coerceIn(0, Protocol.SR_OPTIONS.size - 1)
        set(v) {
            val c = v.coerceIn(0, Protocol.SR_OPTIONS.size - 1)
            field = c
            prefs.edit().putInt(KEY_FIFO_INDEX, c).apply()
        }

    var cfgPollDuration: Double = (prefs.getString(KEY_POLL_DURATION, null)?.toDoubleOrNull() ?: 10.0)
        .let { if (it.isFinite() && it >= 0.1 && it <= 3600.0) it else 10.0 }
        set(v) {
            field = v
            prefs.edit().putString(KEY_POLL_DURATION, v.toString()).apply()
        }

    var cfgRealtime: Boolean = prefs.getBoolean(KEY_REALTIME, true)
        set(v) {
            field = v
            prefs.edit().putBoolean(KEY_REALTIME, v).apply()
        }

    var cfgWindow: WindowType = parseWindow(prefs.getString(KEY_WINDOW, null))
        set(v) {
            field = v
            prefs.edit().putString(KEY_WINDOW, v.name).apply()
        }

    var cfgRemoveDc: Boolean = prefs.getBoolean(KEY_REMOVE_DC, true)
        set(v) {
            field = v
            prefs.edit().putBoolean(KEY_REMOVE_DC, v).apply()
        }

    var cfgScaleDb: Boolean = prefs.getBoolean(KEY_SCALE_DB, false)
        set(v) {
            field = v
            prefs.edit().putBoolean(KEY_SCALE_DB, v).apply()
        }

    var waveDcRemoved: Boolean = prefs.getBoolean(KEY_WAVE_DC, false)
        set(v) {
            field = v
            prefs.edit().putBoolean(KEY_WAVE_DC, v).apply()
        }

    // ------------------------------------------------------------------ #
    // Estado de conexión
    // ------------------------------------------------------------------ #
    @Volatile
    var sensor: Sensor? = null
        private set
    var connStatus: String = STATUS_DISCONNECTED
        private set
    var connecting: Boolean = false
        private set

    /** Hay una solicitud de permiso USB en curso (bloquea la interfaz igual que [connecting]). */
    var awaitingPermission: Boolean = false
        private set
    var lastConnError: String? = null
        private set

    /** Nombre interno del dispositivo USB conectado (null si es el simulador o no hay conexión). */
    var connectedUsbName: String? = null
        private set

    // ------------------------------------------------------------------ #
    // Estado de medición
    // ------------------------------------------------------------------ #
    val buffer = GrowBuffer(4)
    var busy: Boolean = false
        private set
    var live: Boolean = false
        private set
    var measMode: MeasMode = MeasMode.POLL
        private set
    var measFs: Double = 20.0
        private set
    var measDuration: Double = 10.0
        private set
    var progressFraction: Float = 0f
        private set
    var progressIndeterminate: Boolean = false
        private set
    var summaryText: String = ""
        private set
    var errorText: String? = null
        private set
    var startWarning: String? = null
        private set

    private var detachedDuringMeasurement = false

    @Volatile
    private var stopRequested = false
    private var workerThread: Thread? = null

    // ------------------------------------------------------------------ #
    // Estado del espectro
    // ------------------------------------------------------------------ #
    var spectrum: SpectrumResult? = null
        private set
    var spectrumComputing: Boolean = false
        private set
    var spectrumError: String? = null
        private set

    @Volatile
    private var specGen = 0

    private val spectrumExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "wtvb-spectrum").apply { isDaemon = true }
    }

    // ------------------------------------------------------------------ #
    // USB: permiso, conexión y eventos de conexión/desconexión
    // ------------------------------------------------------------------ #
    private data class UsbRequest(val deviceName: String, val baud: Int, val address: Int)

    private var pendingUsb: UsbRequest? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_USB_PERMISSION) return
            val req = pendingUsb ?: return
            pendingUsb = null
            awaitingPermission = false
            if (closed) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted) {
                connectUsbNow(req)
            } else {
                lastConnError = "Permiso de acceso al dispositivo USB denegado."
                connStatus = STATUS_DISCONNECTED
                toast(lastConnError!!)
                notifyConnection()
            }
        }
    }

    private val usbEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (closed) return
            when (intent?.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> notifyUsbDevices()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = intent.let {
                        IntentCompat.getParcelableExtra(it, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    }
                    handleUsbDetached(device?.deviceName)
                }
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            app, usbReceiver, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val usbFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(app, usbEventsReceiver, usbFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun handleUsbDetached(deviceName: String?) {
        val pending = pendingUsb
        if (awaitingPermission && (deviceName == null || pending?.deviceName == deviceName)) {
            pendingUsb = null
            awaitingPermission = false
            connStatus = STATUS_DISCONNECTED
            lastConnError = "El dispositivo USB se retiró antes de conceder el permiso."
            notifyConnection()
        }
        val usbName = connectedUsbName
        if (usbName != null && (deviceName == null || usbName == deviceName)) {
            dropConnection(STATUS_DETACHED)
        }
        notifyUsbDevices()
    }

    /** Desconecta el sensor (p. ej. al retirar el cable USB) y libera el puerto. */
    private fun dropConnection(status: String) {
        if (busy) detachedDuringMeasurement = true
        try {
            sensor?.close()
        } catch (_: Exception) {
        }
        sensor = null
        connectedUsbName = null
        lastConnError = null
        connStatus = status
        notifyConnection()
    }

    fun connectUsb(deviceName: String, baud: Int, address: Int) {
        if (closed || busy || connecting || awaitingPermission || sensor != null) return
        lastConnError = null
        val driver = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
                .firstOrNull { it.device.deviceName == deviceName }
        } catch (_: Exception) {
            null
        }
        if (driver == null) {
            lastConnError = "No se encontró el dispositivo USB seleccionado. Actualiza la lista (↻) y vuelve a intentarlo."
            toast(lastConnError!!)
            notifyConnection()
            return
        }
        if (!usbManager.hasPermission(driver.device)) {
            pendingUsb = UsbRequest(deviceName, baud, address)
            awaitingPermission = true
            connStatus = "Solicitando permiso USB…"
            notifyConnection()
            try {
                val intent = Intent(ACTION_USB_PERMISSION).setPackage(app.packageName)
                val pi = PendingIntent.getBroadcast(
                    app, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                usbManager.requestPermission(driver.device, pi)
            } catch (e: Exception) {
                pendingUsb = null
                awaitingPermission = false
                lastConnError = "No se pudo solicitar el permiso USB: ${e.message}"
                connStatus = STATUS_DISCONNECTED
                toast(lastConnError!!)
                notifyConnection()
            }
            return
        }
        connectUsbNow(UsbRequest(deviceName, baud, address))
    }

    private fun connectUsbNow(req: UsbRequest) {
        if (closed) return
        connecting = true
        connStatus = "Conectando…"
        notifyConnection()
        Thread({
            var s: Sensor? = null
            var temp = 0.0
            var err: String? = null
            try {
                if (closed) throw SensorError("Sesión cerrada.")
                val driver = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
                    .firstOrNull { it.device.deviceName == req.deviceName }
                    ?: throw SensorError("El dispositivo USB ya no está conectado.")
                val port = driver.ports.firstOrNull() ?: throw SensorError("El dispositivo USB no tiene puertos serie.")
                val io = UsbSerialIo(usbManager, port, req.baud)
                val ms = ModbusSensor(io, req.baud, req.address)
                s = ms
                ms.readAcc()
                temp = ms.readTemperature()
            } catch (e: Exception) {
                try {
                    s?.close()
                } catch (_: Exception) {
                }
                err = when (e) {
                    is SensorError -> e.message
                    is IOException -> "Error USB: ${e.message}"
                    else -> e.message ?: e.toString()
                }
            }
            val sensorOk = s
            val tempOk = temp
            val errOk = err
            main.post { finishConnect(sensorOk, tempOk, errOk, req.deviceName) }
        }, "wtvb-connect").apply { isDaemon = true }.start()
    }

    fun connectSimulator() {
        if (closed || busy || connecting || awaitingPermission || sensor != null) return
        lastConnError = null
        connecting = true
        connStatus = "Conectando…"
        notifyConnection()
        var s: SimulatedSensor? = null
        var temp = 0.0
        var err: String? = null
        try {
            s = SimulatedSensor()
            s.readAcc()
            temp = s.readTemperature()
        } catch (e: Exception) {
            err = e.message ?: e.toString()
        }
        finishConnect(s, temp, err, null)
    }

    private fun finishConnect(s: Sensor?, temp: Double, err: String?, usbDeviceName: String?) {
        if (closed) {
            try {
                s?.close()
            } catch (_: Exception) {
            }
            return
        }
        connecting = false
        var finalErr = err
        var finalSensor = s
        if (finalErr == null && finalSensor != null && usbDeviceName != null) {
            val present = try {
                usbManager.deviceList.values.any { it.deviceName == usbDeviceName }
            } catch (_: Exception) {
                false
            }
            if (!present) {
                try {
                    finalSensor.close()
                } catch (_: Exception) {
                }
                finalSensor = null
                finalErr = "El dispositivo USB ya no está conectado."
            }
        }
        if (finalErr != null || finalSensor == null) {
            try {
                finalSensor?.close()
            } catch (_: Exception) {
            }
            sensor = null
            connectedUsbName = null
            connStatus = STATUS_DISCONNECTED
            lastConnError = finalErr ?: "Error desconocido"
            toast("No se pudo conectar: $lastConnError")
        } else {
            sensor = finalSensor
            connectedUsbName = usbDeviceName
            lastConnError = null
            connStatus = String.format(Locale.US, "Conectado – Temperatura: %.1f °C", temp)
        }
        notifyConnection()
    }

    fun disconnect() {
        if (closed || busy || connecting || awaitingPermission) return
        try {
            sensor?.close()
        } catch (_: Exception) {
        }
        sensor = null
        connectedUsbName = null
        lastConnError = null
        connStatus = STATUS_DISCONNECTED
        notifyConnection()
    }

    // ------------------------------------------------------------------ #
    // Medición
    // ------------------------------------------------------------------ #
    fun startMeasurement() {
        if (closed || busy || connecting || awaitingPermission) return
        val s = sensor ?: return

        val mode = cfgMode
        val fs: Double
        val srCode: Int?
        val duration: Double
        var warning: String? = null
        if (mode == MeasMode.POLL) {
            fs = Protocol.POLL_RATES[cfgPollRateIndex.coerceIn(0, Protocol.POLL_RATES.size - 1)].toDouble()
            srCode = null
            duration = cfgPollDuration
            val baud = s.baud
            if (baud != null && fs > 0.9 * baud / 190.0) {
                warning = "Aviso: con $baud baud el máximo teórico es ≈${Math.round(baud / 190.0)} Hz; " +
                    "la frecuencia real será menor."
            }
        } else {
            val opt = Protocol.SR_OPTIONS[cfgFifoIndex.coerceIn(0, Protocol.SR_OPTIONS.size - 1)]
            srCode = opt.code
            fs = opt.fs.toDouble()
            duration = Protocol.FIFO_SAMPLES / fs
        }
        val realtime = cfgRealtime && mode == MeasMode.POLL

        buffer.clear()
        specGen++
        spectrum = null
        spectrumComputing = false
        spectrumError = null
        measMode = mode
        measFs = fs
        measDuration = duration
        live = realtime
        errorText = null
        summaryText = ""
        startWarning = warning
        progressFraction = 0f
        progressIndeterminate = (mode == MeasMode.FIFO)
        busy = true
        stopRequested = false
        detachedDuringMeasurement = false
        MeasurementService.start(app)
        notifyMeasurement()
        notifySpectrum()

        val cb = object : AcquisitionCallbacks {
            override fun onChunk(chunk: Chunk) {
                main.post {
                    if (!closed) handleChunk(chunk)
                }
            }

            override fun onProgress(elapsed: Double) {
                main.post {
                    if (!closed) handleProgress(elapsed)
                }
            }
        }
        val thread = Thread({
            var msg = ""
            var failure: String? = null
            try {
                msg = Acquisition.run(s, mode, fs, duration, realtime, srCode, { stopRequested || closed }, cb)
            } catch (e: AbortedException) {
                msg = "Medición detenida."
            } catch (e: SensorError) {
                failure = e.message
            } catch (e: Exception) {
                failure = "Error inesperado: $e"
            }
            // La temperatura se lee en el hilo trabajador: puede bloquear hasta el timeout Modbus.
            var temp: Double? = null
            if (!closed && sensor === s) {
                try {
                    temp = s.readTemperature()
                } catch (_: Exception) {
                }
            }
            val finalMsg = msg
            val finalFailure = failure
            val finalTemp = temp
            main.post {
                if (!closed) handleDone(finalMsg, finalFailure, finalTemp)
            }
        }, "wtvb-acquire").apply { isDaemon = true }
        workerThread = thread
        thread.start()
    }

    fun stopMeasurement() {
        if (busy) stopRequested = true
    }

    private fun handleChunk(chunk: Chunk) {
        buffer.append(chunk.data)
        if (live) notifyLive()
    }

    private fun handleProgress(elapsed: Double) {
        if (measMode == MeasMode.POLL && measDuration > 0) {
            progressFraction = minOf(1.0, elapsed / measDuration).toFloat()
        }
        notifyMeasurement()
    }

    private fun handleDone(msg: String, failure: String?, temp: Double?) {
        workerThread = null
        live = false
        busy = false
        val detached = detachedDuringMeasurement
        detachedDuringMeasurement = false
        val fail = if (detached) "El sensor USB se retiró durante la medición." else failure
        errorText = fail
        progressIndeterminate = false
        val stopped = msg.startsWith("Medición detenida")
        if (fail == null && !stopped) progressFraction = 1f
        MeasurementService.stop(app)
        if (fail != null) {
            toast("Error de adquisición: $fail")
        }
        val n = buffer.rows
        if (n >= 2) {
            val span = buffer[n - 1, 0] - buffer[0, 0]
            val fsEff = if (span > 0) (n - 1) / span else Double.NaN
            var text = "$n muestras en ${"%.2f".format(Locale.US, span)} s – frecuencia efectiva " +
                "${"%.1f".format(Locale.US, fsEff)} Hz (solicitada ${fmtG(measFs)} Hz)"
            if (msg.isNotEmpty()) text += ". $msg"
            if (measMode == MeasMode.POLL && fsEff < 0.95 * measFs) {
                text += ". La frecuencia efectiva es menor que la pedida: sube los baudios del sensor."
            }
            summaryText = text
        } else {
            summaryText = buildString {
                append("Sin datos.")
                if (msg.isNotEmpty()) append(' ').append(msg)
                if (fail != null) append(' ').append(fail)
            }
        }

        // Actualiza la temperatura (leída en el hilo trabajador tras terminar la medición).
        if (temp != null && sensor != null) {
            connStatus = String.format(Locale.US, "Conectado – Temperatura: %.1f °C", temp)
            notifyConnection()
        }

        notifyMeasurement()
        refreshSpectrum(resetView = true)
    }

    // ------------------------------------------------------------------ #
    // Espectro (ejecutor de un solo hilo, cancelable y secuencial)
    // ------------------------------------------------------------------ #
    fun refreshSpectrum(resetView: Boolean) {
        if (closed || busy) return
        val gen = ++specGen
        val input = Analysis.prepareSpectrum(buffer, cfgWindow, cfgRemoveDc)
        if (input == null) {
            spectrumComputing = false
            spectrum = null
            spectrumError = null
            notifySpectrum()
            return
        }
        spectrumComputing = true
        spectrumError = null
        notifySpectrum()
        try {
            spectrumExecutor.execute {
                val res: SpectrumResult? = try {
                    Analysis.computeSpectrumResult(
                        input, resetView,
                        isCancelled = { closed || gen != specGen },
                    )
                } catch (e: OutOfMemoryError) {
                    val msg = "Sin memoria suficiente para calcular el espectro (N=${input.t.size}). " +
                        "Prueba con una medición más corta."
                    main.post { if (!closed && gen == specGen) finishSpectrum(null, msg) }
                    return@execute
                } catch (e: Exception) {
                    val msg = "Error al calcular el espectro: ${e.message ?: e.toString()}"
                    main.post { if (!closed && gen == specGen) finishSpectrum(null, msg) }
                    return@execute
                }
                main.post { if (!closed && gen == specGen) finishSpectrum(res, null) }
            }
        } catch (_: RejectedExecutionException) {
            spectrumComputing = false
        }
    }

    private fun finishSpectrum(res: SpectrumResult?, err: String?) {
        spectrumComputing = false
        spectrumError = err
        if (res != null) {
            spectrum = res
        } else if (err != null) {
            spectrum = null
        }
        notifySpectrum()
    }

    fun setWindow(window: WindowType) {
        if (cfgWindow == window) return
        cfgWindow = window
        if (!busy) refreshSpectrum(resetView = false)
    }

    fun setRemoveDc(on: Boolean) {
        if (cfgRemoveDc == on) return
        cfgRemoveDc = on
        if (!busy) refreshSpectrum(resetView = false)
    }

    // ------------------------------------------------------------------ #
    // Exportación CSV
    // ------------------------------------------------------------------ #
    fun buildWaveformColumns(): List<DoubleArray>? {
        val n = buffer.rows
        if (n < 2) return null
        val t = buffer.column(0)
        val x = buffer.column(1)
        val y = buffer.column(2)
        val z = buffer.column(3)
        if (waveDcRemoved) {
            for (arr in arrayOf(x, y, z)) {
                var mean = 0.0
                for (v in arr) mean += v
                mean /= n
                for (i in 0 until n) arr[i] -= mean
            }
        }
        return listOf(t, x, y, z)
    }

    fun buildSpectrumColumns(): List<DoubleArray>? {
        val sp = spectrum ?: return null
        return listOf(sp.f, sp.ampX, sp.ampY, sp.ampZ)
    }

    fun exportWaveformCsv(uri: Uri, displayName: String) {
        val cols = buildWaveformColumns() ?: return
        exportCsv(uri, displayName, HEADER_WAVE, cols)
    }

    fun exportSpectrumCsv(uri: Uri, displayName: String) {
        val cols = buildSpectrumColumns() ?: return
        exportCsv(uri, displayName, HEADER_SPEC, cols)
    }

    private fun exportCsv(uri: Uri, displayName: String, header: String, columns: List<DoubleArray>) {
        Thread({
            var err: String? = null
            try {
                // "wt" trunca el archivo si el proveedor reutiliza un documento existente más grande.
                val out = app.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("No se pudo abrir el archivo de destino")
                out.use { Csv.write(it, header, columns) }
            } catch (e: Exception) {
                err = e.message ?: e.toString()
            }
            val e = err
            main.post {
                if (closed) return@post
                if (e == null) toast("Guardado: $displayName") else toast("Error al guardar: $e")
            }
        }, "wtvb-export").apply { isDaemon = true }.start()
    }

    // ------------------------------------------------------------------ #
    // Cierre
    // ------------------------------------------------------------------ #
    fun shutdown() {
        if (closed) return
        closed = true
        stopRequested = true
        pendingUsb = null
        awaitingPermission = false
        main.removeCallbacksAndMessages(null)
        // Cerrar primero el puerto desbloquea al trabajador antes de unirlo con un timeout corto.
        try {
            sensor?.close()
        } catch (_: Exception) {
        }
        sensor = null
        connectedUsbName = null
        val t = workerThread
        workerThread = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(600)
            } catch (_: InterruptedException) {
            }
        }
        specGen++
        spectrumComputing = false
        try {
            spectrumExecutor.shutdownNow()
        } catch (_: Exception) {
        }
        try {
            MeasurementService.stop(app)
        } catch (_: Exception) {
        }
        try {
            app.unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
        try {
            app.unregisterReceiver(usbEventsReceiver)
        } catch (_: Exception) {
        }
        listeners.clear()
    }

    // ------------------------------------------------------------------ #
    // Notificaciones (siempre en el hilo principal)
    // ------------------------------------------------------------------ #
    private fun notifyConnection() {
        for (l in listeners) l.onConnectionChanged()
    }

    private fun notifyMeasurement() {
        for (l in listeners) l.onMeasurementStateChanged()
    }

    private fun notifyLive() {
        for (l in listeners) l.onLiveData()
    }

    private fun notifySpectrum() {
        for (l in listeners) l.onSpectrumChanged()
    }

    private fun notifyUsbDevices() {
        for (l in listeners) l.onUsbDevicesChanged()
    }

    private fun toast(msg: String) {
        Toast.makeText(app, msg, Toast.LENGTH_LONG).show()
    }

    companion object {
        /** Nombre ficticio del dispositivo "Simulador (sin sensor)" en la lista de dispositivos. */
        const val SIM_DEVICE = "__SIM__"
        const val ACTION_USB_PERMISSION = "com.witmotion.wtvb05.USB_PERMISSION"
        const val HEADER_WAVE = "tiempo_s,ax_g,ay_g,az_g"
        const val HEADER_SPEC = "frecuencia_hz,ax_g,ay_g,az_g"

        private const val STATUS_DISCONNECTED = "Desconectado"
        private const val STATUS_DETACHED = "Desconectado (sensor USB retirado)"

        private const val PREFS_NAME = "wtvb05_cfg"
        private const val KEY_DEVICE = "device"
        private const val KEY_BAUD = "baud"
        private const val KEY_ADDR = "addr"
        private const val KEY_MODE = "mode"
        private const val KEY_POLL_RATE = "poll_rate_index"
        private const val KEY_FIFO_INDEX = "fifo_index"
        private const val KEY_POLL_DURATION = "poll_duration_s"
        private const val KEY_REALTIME = "realtime"
        private const val KEY_WINDOW = "window"
        private const val KEY_REMOVE_DC = "remove_dc"
        private const val KEY_SCALE_DB = "scale_db"
        private const val KEY_WAVE_DC = "wave_dc_removed"
    }
}
