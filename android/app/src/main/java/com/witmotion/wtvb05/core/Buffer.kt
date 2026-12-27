package com.witmotion.wtvb05.core

/**
 * Buffer creciente de filas x columnas almacenado en un único DoubleArray plano.
 * Cada fila ocupa [cols] valores consecutivos.
 */
class GrowBuffer(val cols: Int = 4, cap: Int = 4096) {
    var data = DoubleArray(cap * cols)
        private set
    var rows = 0
        private set

    fun clear() {
        rows = 0
    }

    fun append(flat: DoubleArray) {
        val m = flat.size / cols
        if (m == 0) return
        ensureCapacity(rows + m)
        System.arraycopy(flat, 0, data, rows * cols, m * cols)
        rows += m
    }

    private fun ensureCapacity(neededRows: Int) {
        val curCap = data.size / cols
        if (neededRows <= curCap) return
        var newCap = maxOf(curCap, 1)
        while (newCap < neededRows) newCap *= 2
        data = data.copyOf(newCap * cols)
    }

    operator fun get(row: Int, col: Int): Double = data[row * cols + col]

    fun copyRange(fromRow: Int, toRow: Int): DoubleArray {
        val from = fromRow * cols
        return data.copyOfRange(from, toRow * cols)
    }

    /** Copia la columna [col] entre las filas [fromRow, toRow). */
    fun column(col: Int, fromRow: Int = 0, toRow: Int = rows): DoubleArray {
        val n = toRow - fromRow
        val out = DoubleArray(n)
        for (i in 0 until n) out[i] = data[(fromRow + i) * cols + col]
        return out
    }
}
