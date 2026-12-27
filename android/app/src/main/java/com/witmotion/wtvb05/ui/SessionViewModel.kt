package com.witmotion.wtvb05.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.witmotion.wtvb05.session.WtvbSession

/** Conserva la sesión (conexión, medición, datos) mientras viva la actividad. */
class SessionViewModel(application: Application) : AndroidViewModel(application) {
    val session = WtvbSession(application)

    override fun onCleared() {
        session.shutdown()
        super.onCleared()
    }
}
