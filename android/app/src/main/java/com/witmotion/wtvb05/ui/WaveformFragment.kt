package com.witmotion.wtvb05.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.ChipGroup
import com.witmotion.wtvb05.R
import com.witmotion.wtvb05.core.Protocol
import com.witmotion.wtvb05.session.SessionListener
import kotlin.math.max
import kotlin.math.min

/** Pestaña «Onda»: forma de onda X/Y/Z con zoom, cursores y quitado de DC. */
class WaveformFragment : Fragment(), SessionListener {

    private lateinit var plotX: PlotView
    private lateinit var plotY: PlotView
    private lateinit var plotZ: PlotView
    private lateinit var plots: List<PlotView>
    private lateinit var chkCursors: MaterialCheckBox
    private lateinit var cursorBar: View
    private lateinit var tvReadout: TextView
    private lateinit var cbCursorMode: Spinner
    private lateinit var lblCount: TextView
    private lateinit var etCount: EditText
    private lateinit var lblPos: TextView
    private lateinit var etPos: EditText
    private lateinit var lblSpacing: TextView
    private lateinit var etSpacing: EditText
    private lateinit var btnPlace: MaterialButton
    private lateinit var chkDcWave: MaterialCheckBox
    private lateinit var btnReset: MaterialButton
    private lateinit var btnExportWave: MaterialButton

    private val shared = SharedX()
    private val cm = CursorManager()
    private var controller: CursorBarController? = null
    private var wasBusy = false

    private val exportWave = CsvExportLauncher(this, "wtvb05_onda") { uri, name ->
        session.exportWaveformCsv(uri, name)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_waveform, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val s = session
        plotX = view.findViewById(R.id.plotX)
        plotY = view.findViewById(R.id.plotY)
        plotZ = view.findViewById(R.id.plotZ)
        plots = listOf(plotX, plotY, plotZ)

        val names = listOf("X", "Y", "Z")
        val colors = intArrayOf(Protocol.AXIS_X_COLOR, Protocol.AXIS_Y_COLOR, Protocol.AXIS_Z_COLOR)
        for ((i, p) in plots.withIndex()) {
            p.title = getString(R.string.wave_title_format, names[i])
            p.xLabel = getString(R.string.axis_time)
            p.xUnit = "s"
            p.yUnit = "g"
            p.addCurve(names[i], colors[i])
        }
        shared.bind(plots)
        cm.primary = plotX
        cm.plots = plots
        cm.multiAxisReadout = true
        for (p in plots) p.cursorManager = cm

        // Modo de arrastre: Mover / Zoom X / Zoom Y / Zoom XY
        val chipGroup = view.findViewById<ChipGroup>(R.id.chipGroupMode)
        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val mode = when (checkedIds.firstOrNull()) {
                R.id.chipX -> DragMode.X
                R.id.chipY -> DragMode.Y
                R.id.chipXY -> DragMode.XY
                else -> DragMode.PAN
            }
            for (p in plots) p.dragMode = mode
        }
        btnReset = view.findViewById(R.id.btnReset)
        chkCursors = view.findViewById(R.id.chkCursors)
        cursorBar = view.findViewById(R.id.cursorBar)
        tvReadout = view.findViewById(R.id.tvReadout)
        cbCursorMode = view.findViewById(R.id.cbCursorMode)
        lblCount = view.findViewById(R.id.lblCount)
        etCount = view.findViewById(R.id.etCount)
        lblPos = view.findViewById(R.id.lblPos)
        etPos = view.findViewById(R.id.etPos)
        lblSpacing = view.findViewById(R.id.lblSpacing)
        etSpacing = view.findViewById(R.id.etSpacing)
        btnPlace = view.findViewById(R.id.btnPlace)
        chkDcWave = view.findViewById(R.id.chkDcWave)
        btnExportWave = view.findViewById(R.id.btnExportWave)

        controller = CursorBarController(
            cm, chkCursors, cursorBar, tvReadout, cbCursorMode, lblCount, etCount,
            lblPos, etPos, lblSpacing, etSpacing, btnPlace,
        ) { plots.forEach { it.invalidate() } }
        controller?.attach()

        btnReset.setOnClickListener {
            plotX.resetView()
            cm.ensureCursorsInData()
            plots.forEach { it.invalidate() }
            controller?.sync()
        }

        chkDcWave.isChecked = s.waveDcRemoved
        chkDcWave.setOnCheckedChangeListener { _, checked ->
            if (s.waveDcRemoved == checked) return@setOnCheckedChangeListener
            s.waveDcRemoved = checked
            if (!s.live && !s.busy) refreshWaveform(resetView = false)
        }

        btnExportWave.setOnClickListener { exportWave.launch() }

        wasBusy = s.busy
        if (!s.busy && s.buffer.rows >= 2) {
            refreshWaveform(resetView = true)
        } else {
            controller?.sync()
        }
        refreshUi()
        session.addListener(this)
    }

    override fun onDestroyView() {
        session.removeListener(this)
        controller?.detach()
        controller = null
        cm.onChange = null
        cm.plots = emptyList()
        cm.primary = null
        if (::plots.isInitialized) {
            for (p in plots) p.cursorManager = null
            shared.bind(emptyList())
        }
        super.onDestroyView()
    }

    // ------------------------------------------------------------------ //
    // Dibujo de la forma de onda
    // ------------------------------------------------------------------ //
    /** Muestra la medición completa del buffer (con o sin DC) y reajusta la vista. */
    private fun refreshWaveform(resetView: Boolean) {
        val s = session
        val n = s.buffer.rows
        if (n < 2) {
            plots.forEach { it.clearData() }
            controller?.sync()
            return
        }
        val t = s.buffer.column(0)
        var x = s.buffer.column(1)
        var y = s.buffer.column(2)
        var z = s.buffer.column(3)
        if (s.waveDcRemoved) {
            x = removeMean(x)
            y = removeMean(y)
            z = removeMean(z)
        }
        plots[0].setCurveData(0, t, x)
        plots[1].setCurveData(0, t, y)
        plots[2].setCurveData(0, t, z)
        if (resetView) plotX.resetView()
        cm.ensureCursorsInData()
        plots.forEach { it.invalidate() }
        controller?.sync()
    }

    /** Actualización en vivo: últimos 10 s, con DC restado sobre la ventana visible. */
    private fun updateLive() {
        val s = session
        if (!s.live) return
        val n = s.buffer.rows
        if (n == 0) return
        val tLast = s.buffer[n - 1, 0]
        val target = tLast - Protocol.LIVE_WINDOW_S
        // Búsqueda binaria: primer índice con t >= tLast - LIVE_WINDOW_S
        var lo = 0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (s.buffer[mid, 0] < target) lo = mid + 1 else hi = mid
        }
        val i0 = lo
        val m = n - i0
        val t = s.buffer.column(0, i0, n)
        for (k in 0 until 3) {
            val y = s.buffer.column(k + 1, i0, n)
            if (s.waveDcRemoved) {
                var mean = 0.0
                for (v in y) mean += v
                mean /= m
                for (i in 0 until m) y[i] -= mean
            }
            plots[k].setCurveData(0, t, y)
        }
        val loX = max(0.0, tLast - Protocol.LIVE_WINDOW_S)
        val hiX = max(tLast, min(Protocol.LIVE_WINDOW_S, s.measDuration))
        val pad = 0.01 * (hiX - loX)
        plotX.setXView(loX - pad, hiX + pad)
    }

    private fun removeMean(a: DoubleArray): DoubleArray {
        var mean = 0.0
        for (v in a) mean += v
        mean /= a.size.coerceAtLeast(1)
        val out = DoubleArray(a.size)
        for (i in a.indices) out[i] = a[i] - mean
        return out
    }

    private fun refreshUi() {
        val s = session
        btnExportWave.isEnabled = !s.busy && s.buffer.rows >= 2
    }

    // ------------------------------------------------------------------ //
    // Avisos de la sesión
    // ------------------------------------------------------------------ //
    override fun onMeasurementStateChanged() {
        if (!::plotX.isInitialized) return
        val s = session
        if (s.busy) {
            if (!wasBusy) {
                wasBusy = true
                // Nueva medición: se vacían los gráficos (en vivo se van llenando con onLiveData).
                plots.forEach { it.clearData() }
                plotX.resetView()
                controller?.sync()
            }
            refreshUi()
            return
        }
        if (wasBusy) {
            wasBusy = false
            if (s.buffer.rows >= 2) {
                refreshWaveform(resetView = true)
            } else {
                plots.forEach { it.clearData() }
                controller?.sync()
            }
        }
        refreshUi()
    }

    override fun onLiveData() {
        if (::plotX.isInitialized) updateLive()
    }
}
