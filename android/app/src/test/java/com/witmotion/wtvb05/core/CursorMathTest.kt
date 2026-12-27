package com.witmotion.wtvb05.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorMathTest {

    @Test
    fun defaultAndClampCounts() {
        assertEquals(5, CursorMath.defaultCount(CursorMode.HARMONICS))
        assertEquals(2, CursorMath.defaultCount(CursorMode.SIDEBANDS))
        assertEquals(1, CursorMath.clampCount(CursorMode.HARMONICS, 0))
        assertEquals(20, CursorMath.clampCount(CursorMode.HARMONICS, 99))
        assertEquals(1, CursorMath.clampCount(CursorMode.SIDEBANDS, -3))
        assertEquals(10, CursorMath.clampCount(CursorMode.SIDEBANDS, 50))
        assertEquals(7, CursorMath.clampCount(CursorMode.HARMONICS, 7))
    }

    @Test
    fun multipliersPerMode() {
        assertEquals(listOf(1, 2, 3, 4), CursorMath.multipliers(CursorMode.HARMONICS, 4))
        assertEquals(listOf(-2, -1, 0, 1, 2), CursorMath.multipliers(CursorMode.SIDEBANDS, 2))
    }

    @Test
    fun linePositions() {
        assertEquals(150.0, CursorMath.lineX(CursorMode.HARMONICS, 50.0, 10.0, 3), 0.0)
        assertEquals(50.0 + 2 * 7.5, CursorMath.lineX(CursorMode.SIDEBANDS, 50.0, 7.5, 2), 0.0)
        assertEquals(50.0 - 2 * 7.5, CursorMath.lineX(CursorMode.SIDEBANDS, 50.0, 7.5, -2), 0.0)
        assertEquals(50.0, CursorMath.lineX(CursorMode.SIDEBANDS, 50.0, 7.5, 0), 0.0)
    }

    @Test
    fun tagsAndBaseLine() {
        assertEquals("H1", CursorMath.lineTag(CursorMode.HARMONICS, 1))
        assertEquals("H5", CursorMath.lineTag(CursorMode.HARMONICS, 5))
        assertEquals("C", CursorMath.lineTag(CursorMode.SIDEBANDS, 0))
        assertEquals("+2", CursorMath.lineTag(CursorMode.SIDEBANDS, 2))
        assertEquals("-1", CursorMath.lineTag(CursorMode.SIDEBANDS, -1))

        assertTrue(CursorMath.isBase(CursorMode.HARMONICS, 1))
        assertFalse(CursorMath.isBase(CursorMode.HARMONICS, 2))
        assertTrue(CursorMath.isBase(CursorMode.SIDEBANDS, 0))
        assertFalse(CursorMath.isBase(CursorMode.SIDEBANDS, 1))
    }

    @Test
    fun lowerAndUpperBound() {
        val xs = doubleArrayOf(0.0, 1.0, 2.0, 2.0, 4.0)
        assertEquals(0, CursorMath.lowerBound(xs, -1.0))
        assertEquals(1, CursorMath.lowerBound(xs, 1.0))
        assertEquals(2, CursorMath.lowerBound(xs, 2.0))
        assertEquals(4, CursorMath.lowerBound(xs, 3.0))
        assertEquals(5, CursorMath.lowerBound(xs, 9.0))
        assertEquals(0, CursorMath.lowerBound(DoubleArray(0), 1.0))

        assertEquals(0, CursorMath.upperBound(xs, -1.0))
        assertEquals(2, CursorMath.upperBound(xs, 1.0))
        assertEquals(4, CursorMath.upperBound(xs, 2.0))
        assertEquals(4, CursorMath.upperBound(xs, 3.0))
        assertEquals(5, CursorMath.upperBound(xs, 9.0))
        assertEquals(0, CursorMath.upperBound(DoubleArray(0), 1.0))
    }

    @Test
    fun nearestIndex_sorted() {
        val xs = doubleArrayOf(0.0, 2.0, 4.0, 6.0)
        assertEquals(0, CursorMath.nearestIndex(xs, sorted = true, xq = 0.4))
        assertEquals(1, CursorMath.nearestIndex(xs, sorted = true, xq = 1.1))
        assertEquals(2, CursorMath.nearestIndex(xs, sorted = true, xq = 3.2))
        assertEquals(3, CursorMath.nearestIndex(xs, sorted = true, xq = 6.0))
        // Fuera del rango (con margen de un paso medio entre muestras = 2.0)
        assertEquals(0, CursorMath.nearestIndex(xs, sorted = true, xq = -1.5))
        assertNull(CursorMath.nearestIndex(xs, sorted = true, xq = -2.01))
        assertNull(CursorMath.nearestIndex(xs, sorted = true, xq = 8.01))
        assertNull(CursorMath.nearestIndex(DoubleArray(0), sorted = true, xq = 1.0))
        assertNull(CursorMath.nearestIndex(xs, sorted = true, xq = Double.NaN))
    }

    @Test
    fun nearestIndex_unsorted() {
        val xs = doubleArrayOf(5.0, 1.0, 3.0, 3.5)
        assertEquals(0, CursorMath.nearestIndex(xs, sorted = false, xq = 4.8))
        assertEquals(1, CursorMath.nearestIndex(xs, sorted = false, xq = 0.5))
        assertEquals(3, CursorMath.nearestIndex(xs, sorted = false, xq = 3.6))
    }
}
