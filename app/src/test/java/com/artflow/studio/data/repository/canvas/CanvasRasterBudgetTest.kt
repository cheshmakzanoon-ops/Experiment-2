package com.artflow.studio.data.repository.canvas

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasRasterBudgetTest {
    @Test
    fun canvasAdmissionReservesSixArgbPlanesAndHandlesLargeInputs() {
        val required = 4096L * 4096 * 4 * 6 * 5 / 3
        assertTrue(CanvasRasterBudget(required).allowsCanvas(4096, 4096))
        assertFalse(CanvasRasterBudget(required - 1).allowsCanvas(4096, 4096))
        val budget = CanvasRasterBudget(Long.MAX_VALUE)
        assertFalse(budget.allowsCanvas(Int.MAX_VALUE, Int.MAX_VALUE))
        assertFalse(budget.allowsCanvas(-1, -1))
        assertFalse(budget.allowsCanvas(2, 0))
    }

    @Test
    fun elevenTwoKPlanesExceedTheReopenBudgetOfA512MiBHeap() {
        val budget = CanvasRasterBudget(512L * 1024 * 1024)
        assertTrue(budget.allows(2048, 2048, 10))
        assertFalse(budget.allows(2048, 2048, 11))
    }

    @Test
    fun exactBoundaryIncludesMasksAndRejectsOverflowWithoutMultiplyingPlaneBytes() {
        val budget = CanvasRasterBudget(64L * 64 * 4 * 3 * 4)
        assertTrue(budget.allows(64, 64, 4))
        assertFalse(budget.allows(64, 64, 5))
        assertFalse(budget.allows(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE))
        assertFalse(budget.allows(64, 64, -1))
        assertTrue(budget.allows(64, 64, 0))
    }
}
