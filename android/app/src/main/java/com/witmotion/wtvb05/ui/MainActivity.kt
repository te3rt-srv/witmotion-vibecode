package com.witmotion.wtvb05.ui

import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayoutMediator
import com.witmotion.wtvb05.R
import com.witmotion.wtvb05.session.SessionListener
import com.witmotion.wtvb05.session.WtvbSession

class MainActivity : AppCompatActivity() {

    private val session: WtvbSession
        get() = ViewModelProvider(this)[SessionViewModel::class.java].session

    private val sessionListener = object : SessionListener {
        override fun onMeasurementStateChanged() {
            updateKeepScreenOn()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val tabs = findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabs)
        val pager = findViewById<ViewPager2>(R.id.pager)
        pager.adapter = object : FragmentStateAdapter(this as FragmentActivity) {
            override fun getItemCount(): Int = 4
            override fun createFragment(position: Int): Fragment = when (position) {
                0 -> ConnectionFragment()
                1 -> MeasurementFragment()
                2 -> WaveformFragment()
                else -> SpectrumFragment()
            }
        }
        // Las 4 pestañas se mantienen vivas para no perder el estado de la interfaz.
        pager.offscreenPageLimit = 3
        // Deslizar horizontalmente está desactivado para no interferir con el desplazamiento de los gráficos.
        pager.isUserInputEnabled = false
        TabLayoutMediator(tabs, pager) { tab, position ->
            tab.text = getString(
                when (position) {
                    0 -> R.string.tab_connection
                    1 -> R.string.tab_measurement
                    2 -> R.string.tab_wave
                    else -> R.string.tab_spectrum
                }
            )
        }.attach()
    }

    override fun onStart() {
        super.onStart()
        session.addListener(sessionListener)
        updateKeepScreenOn()
    }

    override fun onStop() {
        session.removeListener(sessionListener)
        // No dejar la pantalla encendida cuando la actividad no está visible.
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onStop()
    }

    /** Mantiene la pantalla encendida mientras hay una medición en curso y la app está visible. */
    private fun updateKeepScreenOn() {
        if (session.busy) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}

/** Atajo para obtener la sesión desde las pestañas. */
val Fragment.session: WtvbSession
    get() = ViewModelProvider(requireActivity())[SessionViewModel::class.java].session
