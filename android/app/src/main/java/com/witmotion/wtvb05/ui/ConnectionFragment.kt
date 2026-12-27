package com.witmotion.wtvb05.ui

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.witmotion.wtvb05.R
import com.witmotion.wtvb05.core.Protocol
import com.witmotion.wtvb05.session.SessionListener
import com.witmotion.wtvb05.session.WtvbSession
import com.witmotion.wtvb05.usb.UsbDevices
import java.util.Locale

/** Pestaña «Conexión»: selección del adaptador USB-RS485 (o simulador), baudios, dirección y conexión. */
class ConnectionFragment : Fragment(), SessionListener {

    private lateinit var spDevice: Spinner
    private lateinit var btnRefresh: MaterialButton
    private lateinit var spBaud: Spinner
    private lateinit var etAddr: EditText
    private lateinit var btnConnect: MaterialButton
    private lateinit var pbConn: ProgressBar
    private lateinit var tvConnStatus: TextView
    private lateinit var tvConnError: TextView

    /** Nombres internos (deviceName o SIM_DEVICE) que corresponden a cada elemento de [spDevice]. */
    private var entryNames: List<String> = emptyList()
    private var suppress = false
    private var localError: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_connection, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        spDevice = view.findViewById(R.id.spDevice)
        btnRefresh = view.findViewById(R.id.btnRefresh)
        spBaud = view.findViewById(R.id.spBaud)
        etAddr = view.findViewById(R.id.etAddr)
        btnConnect = view.findViewById(R.id.btnConnect)
        pbConn = view.findViewById(R.id.pbConn)
        tvConnStatus = view.findViewById(R.id.tvConnStatus)
        tvConnError = view.findViewById(R.id.tvConnError)

        val s = session
        suppress = true
        spBaud.setItems(
            Protocol.BAUDS.map { it.toString() },
            Protocol.BAUDS.indexOf(s.cfgBaud).coerceAtLeast(0),
        )
        spBaud.onItemSelected { pos ->
            if (!suppress) s.cfgBaud = Protocol.BAUDS.getOrElse(pos) { s.cfgBaud }
        }
        spDevice.onItemSelected { pos ->
            if (!suppress) entryNames.getOrNull(pos)?.let { s.cfgDeviceName = it }
        }
        etAddr.setText(String.format(Locale.US, "0x%02X", s.cfgAddr))
        etAddr.onTextChanged {
            if (localError != null) {
                localError = null
                refreshUi()
            }
        }
        btnRefresh.setOnClickListener {
            hideKeyboard()
            refreshDevices()
        }
        btnConnect.setOnClickListener { toggleConnection() }

        refreshDevices()
        refreshUi()
        session.addListener(this)
        view.post { suppress = false }
    }

    override fun onResume() {
        super.onResume()
        // Al volver a la pestaña se actualiza la lista de dispositivos USB conectados.
        if (::spDevice.isInitialized) refreshDevices()
    }

    override fun onDestroyView() {
        session.removeListener(this)
        super.onDestroyView()
    }

    // ------------------------------------------------------------------ //
    // Lista de dispositivos
    // ------------------------------------------------------------------ //
    private fun refreshDevices() {
        if (!isAdded || !::spDevice.isInitialized) return
        val s = session
        val usb = requireContext().getSystemService(Context.USB_SERVICE) as UsbManager
        val entries = UsbDevices.list(usb)
        val labels = entries.map { it.label }.toMutableList()
        val names = entries.map { it.deviceName }.toMutableList()
        labels.add(getString(R.string.simulator_label))
        names.add(WtvbSession.SIM_DEVICE)
        entryNames = names

        val want = s.cfgDeviceName
        var sel = entryNames.indexOf(want)
        if (want == null || sel < 0) {
            // Si el dispositivo guardado ya no está, se elige el primer USB o el simulador.
            sel = if (entries.isNotEmpty()) 0 else entryNames.lastIndex
        }
        s.cfgDeviceName = entryNames[sel]

        suppress = true
        spDevice.setItems(labels, sel)
        spDevice.post { suppress = false }
    }

    // ------------------------------------------------------------------ //
    // Conectar / desconectar
    // ------------------------------------------------------------------ //
    private fun toggleConnection() {
        val s = session
        if (s.sensor != null) {
            s.disconnect()
            return
        }
        if (s.busy || s.connecting || s.awaitingPermission) return

        val addr = parseAddr(etAddr.text.toString())
        if (addr == null) {
            localError = getString(R.string.error_addr_invalid)
            refreshUi()
            return
        }
        val dev = entryNames.getOrNull(spDevice.selectedItemPosition)
        if (dev == null) {
            localError = getString(R.string.error_no_devices)
            refreshUi()
            return
        }
        val baud = Protocol.BAUDS.getOrElse(spBaud.selectedItemPosition) { 9600 }

        localError = null
        s.cfgDeviceName = dev
        s.cfgBaud = baud
        s.cfgAddr = addr
        hideKeyboard()

        if (dev == WtvbSession.SIM_DEVICE) {
            s.connectSimulator()
        } else {
            s.connectUsb(dev, baud, addr)
        }
    }

    /** Acepta «50», «0x50», «0X50»…; devuelve null si no es hexadecimal o está fuera de 1..0x7F. */
    private fun parseAddr(text: String): Int? {
        var t = text.trim().lowercase(Locale.ROOT)
        if (t.startsWith("0x")) t = t.substring(2)
        if (t.isEmpty() || t.length > 4) return null
        val v = t.toIntOrNull(16) ?: return null
        return if (v in 1..0x7F) v else null
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(etAddr.windowToken, 0)
        etAddr.clearFocus()
    }

    // ------------------------------------------------------------------ //
    // Interfaz
    // ------------------------------------------------------------------ //
    private fun refreshUi() {
        val s = session
        val connected = s.sensor != null
        val waiting = s.connecting || s.awaitingPermission
        val locked = s.busy || waiting
        val editable = !locked && !connected
        spDevice.isEnabled = editable
        spBaud.isEnabled = editable
        etAddr.isEnabled = editable
        btnRefresh.isEnabled = editable
        btnConnect.isEnabled = !locked
        btnConnect.text = getString(
            if (connected) R.string.btn_disconnect else R.string.btn_connect
        )
        pbConn.visibility = if (waiting) View.VISIBLE else View.GONE
        tvConnStatus.text = s.connStatus
        val err = localError ?: s.lastConnError
        tvConnError.visibility = if (err.isNullOrEmpty()) View.GONE else View.VISIBLE
        tvConnError.text = err ?: ""
    }

    override fun onConnectionChanged() {
        if (::btnConnect.isInitialized) refreshUi()
    }

    override fun onMeasurementStateChanged() {
        if (::btnConnect.isInitialized) refreshUi()
    }

    override fun onUsbDevicesChanged() {
        if (!::spDevice.isInitialized) return
        refreshDevices()
        refreshUi()
    }
}
