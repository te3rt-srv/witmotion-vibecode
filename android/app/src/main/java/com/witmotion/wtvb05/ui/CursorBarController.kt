package com.witmotion.wtvb05.ui

import android.view.View
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import com.google.android.material.checkbox.MaterialCheckBox
import com.witmotion.wtvb05.R
import com.witmotion.wtvb05.core.CursorMode
import com.witmotion.wtvb05.core.fmtG

/**
 * Controles de la barra de cursores (modo, nº de armónicos/bandas, posición, espaciado y
 * botón Ubicar), sincronizados con un [CursorManager].
 */
class CursorBarController(
    private val cm: CursorManager,
    private val chkCursors: MaterialCheckBox,
    private val cursorBar: View,
    private val readout: TextView,
    private val cbMode: Spinner,
    private val lblCount: TextView,
    private val etCount: EditText,
    private val lblPos: TextView,
    private val etPos: EditText,
    private val lblSpacing: TextView,
    private val etSpacing: EditText,
    private val btnPlace: View,
    private val onExtraChanged: () -> Unit,
) {
    private var suppress = false
    private var attached = false

    private val ctx get() = cbMode.context

    fun attach() {
        if (attached) return
        attached = true

        cbMode.adapter = ctx.spinnerAdapter(
            listOf(
                ctx.getString(R.string.cursor_mode_harmonics),
                ctx.getString(R.string.cursor_mode_sidebands),
            )
        )
        cbMode.onItemSelected { pos ->
            if (suppress) return@onItemSelected
            cm.setMode(if (pos == 0) CursorMode.HARMONICS else CursorMode.SIDEBANDS)
        }
        chkCursors.setOnCheckedChangeListener { _, checked ->
            if (!suppress) cm.setEnabled(checked)
        }
        btnPlace.setOnClickListener { cm.placeCursors() }

        etCount.onTextChanged { s ->
            if (suppress) return@onTextChanged
            val n = s.trim().toIntOrNull() ?: return@onTextChanged
            if (n != cm.count()) cm.setCount(n)
        }
        etPos.onTextChanged { s ->
            if (suppress) return@onTextChanged
            val v = parseNum(s) ?: return@onTextChanged
            if (!v.isFinite()) return@onTextChanged
            if (cm.cursorMode() == CursorMode.HARMONICS && v <= 0.0) return@onTextChanged
            if (cm.position() != v) cm.setPosition(v)
        }
        etSpacing.onTextChanged { s ->
            if (suppress) return@onTextChanged
            val v = parseNum(s) ?: return@onTextChanged
            if (!v.isFinite() || v <= 0.0) return@onTextChanged
            if (cm.spacing != v) cm.setSpacing(v)
        }

        cm.onChange = {
            sync()
            onExtraChanged()
        }
        sync()
    }

    /** Deja de escuchar cambios del [CursorManager] (al destruirse la vista del fragmento). */
    fun detach() {
        if (!attached) return
        attached = false
        cm.onChange = null
    }

    private fun parseNum(s: String): Double? = s.trim().replace(',', '.').toDoubleOrNull()

    fun sync() {
        suppress = true
        try {
            if (chkCursors.isChecked != cm.enabled) chkCursors.isChecked = cm.enabled
            cursorBar.visibility = if (cm.enabled) View.VISIBLE else View.GONE
            readout.visibility = if (cm.enabled) View.VISIBLE else View.GONE

            val harm = cm.cursorMode() == CursorMode.HARMONICS
            val idx = if (harm) 0 else 1
            if (cbMode.selectedItemPosition != idx) cbMode.setSelection(idx)

            lblCount.text = ctx.getString(
                if (harm) R.string.cursor_harmonics_count else R.string.cursor_sidebands_count
            )
            lblPos.text = ctx.getString(
                if (harm) R.string.cursor_fundamental else R.string.cursor_center
            )
            lblSpacing.visibility = if (harm) View.GONE else View.VISIBLE
            etSpacing.visibility = if (harm) View.GONE else View.VISIBLE

            setNumberText(etCount, cm.count().toString())
            val pos = cm.position()
            if (pos != null) setNumberText(etPos, fmtG(pos, 6)) else etPos.setText("")
            val sp = cm.spacing
            if (sp != null) setNumberText(etSpacing, fmtG(sp, 6)) else etSpacing.setText("")

            readout.text = if (cm.enabled) cm.buildReadout() else ""
        } finally {
            suppress = false
        }
    }

    /** Reescribe el campo sólo si su valor numérico difiere (no molesta al escribir). */
    private fun setNumberText(et: EditText, text: String) {
        val cur = parseNum(et.text.toString())
        val target = text.toDoubleOrNull()
        val same = cur != null && target != null && cur == target
        if (!same) et.setText(text)
    }
}
