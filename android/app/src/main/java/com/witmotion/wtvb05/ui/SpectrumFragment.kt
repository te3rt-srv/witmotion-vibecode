package com.witmotion.wtvb05.ui

import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.witmotion.wtvb05.R
import com.witmotion.wtvb05.core.Protocol
import com.witmotion.wtvb05.core.SpectrumResult
import com.witmotion.wtvb05.core.WindowType
import com.witmotion.wtvb05.session.SessionListener
import java.util.Locale
import kotlin.math.log10
import kotlin.math.max

/** Pestaña «Espectro»: FFT de X/Y/Z con ventana, escala (g / dB), DC, cursores y picos dominantes. */
class SpectrumFragment : Fragment(), SessionListener {

    private lateinit var specView: PlotView
    private lateinit var tvSpecInfo: TextView
    private lateinit var tvReadout: TextView
    private lateinit var cbWin: Spinner
    private lateinit var cbScale: Spinner
    private lateinit var chkDc: MaterialCheckBox
    private lateinit var chkCursors: MaterialCheckBox
    private lateinit var cursorBar: View
    private lateinit var cbCursorMode: Spinner
    private lateinit var lblCount: TextView
    private lateinit var etCount: EditText
    private lateinit var lblPos: TextView
    private lateinit var etPos: EditText
    private lateinit var lblSpacing: TextView
    private lateinit var etSpacing: EditText
    private lateinit var btnPlace: MaterialButton
    private lateinit var btnExportSpec: MaterialButton

    private val cm = CursorManager()
    private var controller: CursorBarController? = null
    private var ready = false

    private val exportSpec = CsvExportLauncher(this, "wtvb05_espectro") { uri, name ->
        session.exportSpectrumCsv(uri, name)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_spectrum, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val s = session
        specView = view.findViewById(R.id.specView)
        tvSpecInfo = view.findViewById(R.id.tvSpecInfo)
        tvReadout = view.findViewById(R.id.tvReadout)
        cbWin = view.findViewById(R.id.cbWin)
        cbScale = view.findViewById(R.id.cbScale)
        chkDc = view.findViewById(R.id.chkDc)
        chkCursors = view.findViewById(R.id.chkCursors)
        cursorBar = view.findViewById(R.id.cursorBar)
        cbCursorMode = view.findViewById(R.id.cbCursorMode)
        lblCount = view.findViewById(R.id.lblCount)
        etCount = view.findViewById(R.id.etCount)
        lblPos = view.findViewById(R.id.lblPos)
        etPos = view.findViewById(R.id.etPos)
        lblSpacing = view.findViewById(R.id.lblSpacing)
        etSpacing = view.findViewById(R.id.etSpacing)
        btnPlace = view.findViewById(R.id.btnPlace)
        btnExportSpec = view.findViewById(R.id.btnExportSpec)

        specView.title = getString(R.string.spec_title_amp)
        specView.xLabel = getString(R.string.axis_freq)
        specView.xUnit = getString(R.string.unit_hz)
        specView.yUnit = getString(R.string.unit_g)
        specView.showLegend = true
        val names = listOf("X", "Y", "Z")
        val colors = intArrayOf(Protocol.AXIS_X_COLOR, Protocol.AXIS_Y_COLOR, Protocol.AXIS_Z_COLOR)
        for (i in names.indices) specView.addCurve(names[i], colors[i])
        cm.primary = specView
        cm.plots = listOf(specView)
        cm.multiAxisReadout = false
        specView.cursorManager = cm

        controller = CursorBarController(
            cm, chkCursors, cursorBar, tvReadout, cbCursorMode, lblCount, etCount,
            lblPos, etPos, lblSpacing, etSpacing, btnPlace,
        ) { specView.invalidate() }
        controller?.attach()

        // Barra de herramientas: ventana, escala y DC
        ready = false
        val windowLabels = WINDOW_TYPES.map { it.label }
        cbWin.setItems(windowLabels, WINDOW_TYPES.indexOf(s.cfgWindow).coerceAtLeast(0))
        cbWin.onItemSelected { pos ->
            if (!ready) return@onItemSelected
            WINDOW_TYPES.getOrNull(pos)?.let { s.setWindow(it) }
        }
        val scaleLabels = listOf(getString(R.string.scale_linear), getString(R.string.scale_db))
        cbScale.setItems(scaleLabels, if (s.cfgScaleDb) 1 else 0)
        cbScale.onItemSelected { pos ->
            if (!ready) return@onItemSelected
            val db = pos == 1
            if (s.cfgScaleDb != db) {
                s.cfgScaleDb = db
                s.refreshSpectrum(resetView = true)
            }
        }
        chkDc.isChecked = s.cfgRemoveDc
        chkDc.setOnCheckedChangeListener { _, checked -> s.setRemoveDc(checked) }

        btnExportSpec.setOnClickListener { exportSpec.launch() }

        session.addListener(this)
        view.post { ready = true }
        onSpectrumChanged()
    }

    override fun onDestroyView() {
        session.removeListener(this)
        controller?.detach()
        controller = null
        cm.onChange = null
        cm.plots = emptyList()
        cm.primary = null
        if (::specView.isInitialized) specView.cursorManager = null
        super.onDestroyView()
    }

    // ------------------------------------------------------------------ //
    // Pintado del espectro
    // ------------------------------------------------------------------ //
    private fun applySpectrum(sp: SpectrumResult) {
        val s = session
        val db = s.cfgScaleDb
        specView.title = getString(if (db) R.string.spec_title_db else R.string.spec_title_amp)
        specView.yUnit = getString(if (db) R.string.unit_db else R.string.unit_g)
        for (k in 0 until 3) {
            val amps = sp.amp(k)
            val y = if (db) DoubleArray(amps.size) { 20.0 * log10(max(amps[it], 1e-9)) } else amps
            specView.setCurveData(k, sp.f, y)
        }
        if (sp.resetView) {
            specView.resetView()
            cm.ensureCursorsInData()
        }
        tvSpecInfo.text = peaksText(sp)
        tvSpecInfo.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_dark))
        controller?.sync()
        specView.invalidate()
    }

    private fun peaksText(sp: SpectrumResult): CharSequence {
        val sb = SpannableStringBuilder()
        sb.append(getString(R.string.spec_peak_prefix))
        val names = listOf("X", "Y", "Z")
        val colors = intArrayOf(Protocol.AXIS_X_COLOR, Protocol.AXIS_Y_COLOR, Protocol.AXIS_Z_COLOR)
        for (k in 0 until 3) {
            if (k > 0) sb.append("  |  ")
            val start = sb.length
            sb.append(names[k])
            sb.setSpan(ForegroundColorSpan(colors[k]), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(
                String.format(
                    Locale.US, getString(R.string.spec_peak_value), sp.peakFreq[k], sp.peakAmp[k]
                )
            )
        }
        sb.append(
            String.format(
                Locale.US, getString(R.string.spec_info_format), sp.fsEff, sp.n, sp.fsEff / sp.n
            )
        )
        return sb
    }

    private fun showInfo(text: CharSequence, error: Boolean = false) {
        tvSpecInfo.text = text
        tvSpecInfo.setTextColor(
            ContextCompat.getColor(requireContext(), if (error) R.color.error_red else R.color.text_dark)
        )
    }

    private fun refreshUi() {
        val s = session
        btnExportSpec.isEnabled = !s.busy && s.spectrum != null
    }

    override fun onSpectrumChanged() {
        if (!::specView.isInitialized) return
        val s = session
        when {
            s.busy -> {
                specView.clearData()
                showInfo(getString(R.string.spec_measuring))
                controller?.sync()
                specView.invalidate()
            }
            s.spectrumComputing -> {
                // Mientras se recalcula se mantiene el espectro anterior en pantalla.
                showInfo(getString(R.string.spec_computing))
            }
            s.spectrumError != null -> {
                specView.clearData()
                showInfo(s.spectrumError!!, error = true)
                controller?.sync()
                specView.invalidate()
            }
            s.spectrum != null -> applySpectrum(s.spectrum!!)
            else -> {
                specView.clearData()
                showInfo(
                    getString(
                        if (s.buffer.rows > 0) R.string.spec_no_data_enough else R.string.spec_no_data
                    )
                )
                controller?.sync()
                specView.invalidate()
            }
        }
        refreshUi()
    }

    companion object {
        private val WINDOW_TYPES: List<WindowType> = WindowType.values().toList()
    }
}
