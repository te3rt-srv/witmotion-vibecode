package com.witmotion.wtvb05.ui

/** Rango X compartido entre varios gráficos (forma de onda X/Y/Z enlazadas). */
class SharedX {
    var auto = true
    var min = 0.0
    var max = 1.0
    internal val plots = ArrayList<PlotView>()

    fun bind(plots: List<PlotView>) {
        this.plots.clear()
        this.plots.addAll(plots)
        for (p in plots) p.sharedX = this
        plots.forEach { it.invalidate() }
    }

    internal fun resetAll() {
        auto = true
        for (p in plots) {
            p.autoY = true
            p.invalidate()
        }
    }

    internal fun invalidateAll() {
        for (p in plots) p.invalidate()
    }
}
