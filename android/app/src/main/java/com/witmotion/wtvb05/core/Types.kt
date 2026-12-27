package com.witmotion.wtvb05.core

/** Modo de adquisición: consulta Modbus continua o ráfaga FIFO de 1024 muestras. */
enum class MeasMode { POLL, FIFO }

/** Ventana de enventanado para el FFT. */
enum class WindowType(val label: String) {
    HANN("Hann"),
    HAMMING("Hamming"),
    BLACKMAN("Blackman"),
    RECTANGULAR("Rectangular"),
}
