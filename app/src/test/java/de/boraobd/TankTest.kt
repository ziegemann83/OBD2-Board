package de.boraobd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TankTest {
    @Test
    fun levelFromGauge() {
        val t = FuelTank(tankSizeL = 55.0)
        t.setLevel(0.5)
        assertEquals(27.5, t.restL!!, 0.01)
        // 27.5 l at 7.5 l/100 km
        assertEquals(366.7, t.rangeKm(7.5)!!, 0.5)
        // no calibration suggestion after an estimated level
        t.add(20.0, 250.0)
        assertNull(t.refuel(40.0, 1.0))
        assertEquals(true, t.exact)
    }

    @Test
    fun fallbackIsPlausible() {
        assertEquals(7.5, FuelTank.fallback(3.0, 0.4), 0.001)
        assertEquals(15.0, FuelTank.fallback(60.0, 30.0), 0.001)
        assertEquals(6.5, FuelTank.fallback(200.0, 13.0), 0.001)
    }

    @Test
    fun restLitersByHand() {
        val t = FuelTank(tankSizeL = 55.0)
        t.setRestLiters(40.0)
        assertEquals(40.0, t.restL!!, 0.001)
        t.add(2.0, 20.0)
        assertEquals(38.0, t.restL!!, 0.001)
        assertEquals(38.0 / 7.5 * 100, t.rangeKm(7.5)!!, 0.1)
    }
}

