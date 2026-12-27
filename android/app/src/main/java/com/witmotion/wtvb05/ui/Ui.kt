package com.witmotion.wtvb05.ui

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import com.witmotion.wtvb05.R
import com.witmotion.wtvb05.core.fmtG
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun Context.spinnerAdapter(items: List<String>): ArrayAdapter<String> =
    ArrayAdapter(this, R.layout.spinner_item, items).apply {
        setDropDownViewResource(R.layout.spinner_dropdown_item)
    }

fun Spinner.setItems(items: List<String>, selected: Int = 0) {
    adapter = context.spinnerAdapter(items)
    setSelection(selected.coerceIn(0, maxOf(0, items.size - 1)), false)
}

fun Spinner.onItemSelected(action: (Int) -> Unit) {
    onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            action(position)
        }

        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
}

fun EditText.onTextChanged(action: (String) -> Unit) {
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            action(s?.toString() ?: "")
        }
    })
}

fun timestamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

fun formatDuration(v: Double): String = fmtG(v, 6)
