package com.witmotion.wtvb05.ui

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment

/**
 * Lanza el selector de documentos para exportar un CSV con el nombre
 * `"${prefix}_${timestamp()}.csv"` y entrega el [Uri] elegido junto con ese nombre.
 */
class CsvExportLauncher(
    fragment: Fragment,
    private val prefix: String,
    private val onUri: (Uri, String) -> Unit,
) {
    private var pendingName: String? = null

    private val launcher = fragment.registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        val name = pendingName
        pendingName = null
        if (uri != null && name != null) onUri(uri, name)
    }

    fun launch() {
        val name = "${prefix}_${timestamp()}.csv"
        pendingName = name
        launcher.launch(name)
    }
}
