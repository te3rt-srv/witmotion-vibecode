package com.witmotion.wtvb05.ui

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.witmotion.wtvb05.R
import com.witmotion.wtvb05.core.MeasMode
import com.witmotion.wtvb05.core.Protocol
import com.witmotion.wtvb05.session.SessionListener
import kotlin.math.roundToInt

/** Pestaña «Medición»: modo (consulta Modbus / ráfaga FIFO), frecuencia, duración, inicio/parada y exportación. */
class MeasurementFragment : Fragment(), SessionListener {

    private lateinit var spMode: Spinner
    private lateinit var spFs: Spinner
    private lateinit var etDur: EditText
    private lateinit var chkRt: MaterialCheckBox
    private lateinit var tvModeInfo: TextView
    private lateinit var btnStart: MaterialButton
    private lateinit var btnStop: MaterialButton
    private lateinit var progress: LinearProgressIndicator
    private lateinit var tvSummary: TextView
    private lateinit var tvError: TextView
    private lateinit var btnExpWave: MaterialButton
    private lateinit var btnExpSpec: MaterialButton

    /** Se pone en true cuando los spinners ya tienen sus elementos colocados (evita ecos de selección). */
    private var ready = false
    private var localError: String? = null

    private val exportWave = CsvExportLauncher(this, "wtvb05_onda") { uri, name ->
        session.exportWaveformCsv(uri, name)
    }

    private val exportSpec = CsvExportLauncher(this, "wtvb05_espectro") { uri, name ->
        session.exportSpectrumCsv(uri, name)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_measurement, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        spMode = view.findViewById(R.id.spMode)
        spFs = view.findViewById(R.id.spFs)
        etDur = view.findViewById(R.id.etDur)
        chkRt = view.findViewById(R.id.chkRt)
        tvModeInfo = view.findViewById(R.id.tvModeInfo)
        btnStart = view.findViewById(R.id.btnStart)
        btnStop = view.findViewById(R.id.btnStop)
        progress = view.findViewById(R.id.progress)
        tvSummary = view.findViewById(R.id.tvSummary)
        tvError = view.findViewById(R.id.tvError)
        btnExpWave = view.findViewById(R.id.btnExpWave)
        btnExpSpec = view.findViewById(R.id.btnExpSpec)

        val s = session
        ready = false
        val modeLabels = listOf(
            getString(R.string.mode_poll),
            getString(R.string.mode_fifo),
        )
        spMode.setItems(modeLabels, if (s.cfgMode == MeasMode.FIFO) 1 else 0)
        spMode.onItemSelected { pos ->
            if (!ready) return@onItemSelected
            val mode = if (pos == 1) MeasMode.FIFO else MeasMode.POLL
            if (s.cfgMode == mode) return@onItemSelected
            if (s.cfgMode == MeasMode.POLL) commitPollDuration()
            s.cfgMode = mode
            populateFs()
            updateDurField()
            localError = null
            refreshUi()
        }
        spFs.onItemSelected { pos ->
            if (!ready) return@onItemSelected
            if (s.cfgMode == MeasMode.POLL) {
                s.cfgPollRateIndex = pos.coerceIn(0, Protocol.POLL_RATES.size - 1)
            } else {
                s.cfgFifoIndex = pos.coerceIn(0, Protocol.SR_OPTIONS.size - 1)
                updateDurField()
            }
            refreshUi()
        }
        populateFs()

        chkRt.isChecked = s.cfgRealtime
        chkRt.setOnCheckedChangeListener { _, checked ->
            if (ready) s.cfgRealtime = checked
        }
        if (s.cfgMode == MeasMode.FIFO) {
            val fs = Protocol.SR_OPTIONS[s.cfgFifoIndex.coerceIn(0, Protocol.SR_OPTIONS.size - 1)].fs
            etDur.setText(formatDuration(Protocol.FIFO_SAMPLES.toDouble() / fs))
        } else {
            etDur.setText(formatDuration(s.cfgPollDuration))
        }
        etDur.onTextChanged { text ->
            if (ready && s.cfgMode == MeasMode.POLL) {
                parseDuration(text)?.let { s.cfgPollDuration = it }
                if (localError != null) {
                    localError = null
                    refreshUi()
                }
            }
        }
        etDur.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && s.cfgMode == MeasMode.POLL) {
                val v = parseDuration(etDur.text.toString())
                if (v == null) {
                    etDur.setText(formatDuration(s.cfgPollDuration))
                    if (localError != null) {
                        localError = null
                        refreshUi()
                    }
                } else {
                    s.cfgPollDuration = v
                }
            }
        }

        btnStart.setOnClickListener { onStartClicked() }
        btnStop.setOnClickListener { session.stopMeasurement() }
        btnExpWave.setOnClickListener { exportWave.launch() }
        btnExpSpec.setOnClickListener { exportSpec.launch() }

        refreshUi()
        session.addListener(this)
        view.post { ready = true }
    }

    override fun onDestroyView() {
        session.removeListener(this)
        super.onDestroyView()
    }

    // ------------------------------------------------------------------ //
    // Modo / frecuencia / duración
    // ------------------------------------------------------------------ //
    private fun populateFs() {
        val s = session
        ready = false
        if (s.cfgMode == MeasMode.POLL) {
            spFs.setItems(
                Protocol.POLL_RATES.map { "$it Hz" },
                s.cfgPollRateIndex.coerceIn(0, Protocol.POLL_RATES.size - 1),
            )
        } else {
            spFs.setItems(
                Protocol.SR_OPTIONS.map { it.label },
                s.cfgFifoIndex.coerceIn(0, Protocol.SR_OPTIONS.size - 1),
            )
        }
        // El eco de selección del spinner llega durante el layout; se reactiva después.
        spFs.post { ready = true }
    }

    private fun updateDurField() {
        val s = session
        if (s.cfgMode == MeasMode.FIFO) {
            val fs = Protocol.SR_OPTIONS[s.cfgFifoIndex.coerceIn(0, Protocol.SR_OPTIONS.size - 1)].fs
            etDur.setText(formatDuration(Protocol.FIFO_SAMPLES.toDouble() / fs))
        } else {
            etDur.setText(formatDuration(s.cfgPollDuration))
        }
        etDur.isEnabled = !s.busy && s.cfgMode == MeasMode.POLL
    }

    /** Guarda en la sesión el tiempo escrito si es válido; si no, restaura el último valor válido. */
    private fun commitPollDuration(): Double? {
        val v = parseDuration(etDur.text.toString())
        if (v != null) {
            session.cfgPollDuration = v
        } else {
            etDur.setText(formatDuration(session.cfgPollDuration))
        }
        return v
    }

    private fun parseDuration(text: String): Double? {
        val v = text.trim().replace(',', '.').toDoubleOrNull() ?: return null
        if (!v.isFinite() || v < MIN_DURATION || v > MAX_DURATION) return null
        return v
    }

    private fun modeInfo(): String = if (session.cfgMode == MeasMode.POLL) {
        getString(R.string.mode_poll_info)
    } else {
        getString(R.string.mode_fifo_info)
    }

    // ------------------------------------------------------------------ //
    // Inicio / parada
    // ------------------------------------------------------------------ //
    private fun onStartClicked() {
        val s = session
        if (s.sensor == null) {
            localError = getString(R.string.error_connect_first)
            refreshUi()
            return
        }
        if (s.busy || s.connecting || s.awaitingPermission) return
        if (s.cfgMode == MeasMode.POLL) {
            val v = parseDuration(etDur.text.toString())
            if (v == null) {
                localError = getString(R.string.error_duration_invalid)
                refreshUi()
                return
            }
            s.cfgPollDuration = v
        }
        localError = null
        hideKeyboard()
        s.startMeasurement()
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(etDur.windowToken, 0)
        etDur.clearFocus()
    }

    // ------------------------------------------------------------------ //
    // Interfaz
    // ------------------------------------------------------------------ //
    private fun refreshUi() {
        val s = session
        val busy = s.busy
        val poll = s.cfgMode == MeasMode.POLL
        spMode.isEnabled = !busy
        spFs.isEnabled = !busy
        etDur.isEnabled = !busy && poll
        chkRt.isEnabled = !busy && poll
        btnStart.isEnabled = s.sensor != null && !busy && !s.connecting && !s.awaitingPermission
        btnStop.isEnabled = busy
        tvModeInfo.text = modeInfo()

        // Barra de progreso: indeterminada en FIFO, porcentaje en consulta continua.
        val indet = busy && s.progressIndeterminate
        if (progress.isIndeterminate != indet) progress.isIndeterminate = indet
        if (!indet) {
            val value = (s.progressFraction * 1000f).roundToInt().coerceIn(0, 1000)
            progress.setProgressCompat(value, true)
        }

        tvSummary.text = if (busy) (s.startWarning ?: getString(R.string.measuring)) else s.summaryText
        tvSummary.visibility = if (tvSummary.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        val err = localError ?: s.errorText
        tvError.text = err ?: ""
        tvError.visibility = if (err.isNullOrEmpty()) View.GONE else View.VISIBLE

        btnExpWave.isEnabled = !busy && s.buffer.rows >= 2
        btnExpSpec.isEnabled = !busy && s.spectrum != null
    }

    override fun onConnectionChanged() {
        if (::btnStart.isInitialized) refreshUi()
    }

    override fun onMeasurementStateChanged() {
        if (::btnStart.isInitialized) refreshUi()
    }

    override fun onSpectrumChanged() {
        if (::btnStart.isInitialized) refreshUi()
    }

    companion object {
        private const val MIN_DURATION = 0.1
        private const val MAX_DURATION = 3600.0
    }
}
