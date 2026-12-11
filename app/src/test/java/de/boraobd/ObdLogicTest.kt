package de.boraobd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdLogicTest {
    @Test
    fun parsesRpmWithNoise() {
        val raw = "SEARCHING...\r41 0C 1A F8\r\r"
        val d = Elm.parsePidReply(raw, Pid.RPM)!!
        assertEquals(1726.0, Elm.decode(Pid.RPM, d)!!, 0.01)
    }

    @Test
    fun parsesWithoutSpaces() {
        val d = Elm.parsePidReply("BUS INIT: ...OK\r410B23\r", Pid.MAP)!!
        assertEquals(35.0, Elm.decode(Pid.MAP, d)!!, 0.01)
    }

    @Test
    fun noDataIsNull() {
        assertNull(Elm.parsePidReply("NO DATA\r", Pid.MAF))
        assertNull(Elm.parsePidReply("41 0D 32\r", Pid.RPM))
    }

    @Test
    fun supportedBitmap() {
        val d = Elm.parsePidReply("41 00 BE 3E B8 11\r", 0x00)!!
        val s = Elm.parseSupported(d)
        assertTrue(Pid.RPM in s)
        assertTrue(Pid.MAP in s)
        assertTrue(Pid.COOLANT in s)
    }

    @Test
    fun voltage() {
        assertEquals(12.6, Elm.parseVoltage("12.6V")!!, 0.001)
        assertNull(Elm.parseVoltage("?"))
    }

    @Test
    fun trims() {
        assertEquals(0.0, Elm.decode(Pid.STFT, intArrayOf(128))!!, 0.001)
        assertEquals(-100.0, Elm.decode(Pid.LTFT, intArrayOf(0))!!, 0.001)
    }

    @Test
    fun idleConsumptionPlausible() {
        val calc = FuelCalculator()
        val lph = calc.litersPerHour(EngineSample(rpm = 800.0, mapKpa = 35.0, iatC = 30.0))!!
        assertTrue("idle $lph", lph in 0.5..1.5)
    }

    @Test
    fun cruiseConsumptionPlausible() {
        val calc = FuelCalculator()
        // ~100 km/h in 5th gear, part load
        val s = EngineSample(rpm = 3000.0, mapKpa = 55.0, iatC = 25.0, speedKmh = 100.0)
        val per100 = calc.litersPer100km(calc.litersPerHour(s)!!, s.speedKmh)!!
        assertTrue("cruise $per100", per100 in 4.0..9.0)
    }

    @Test
    fun fuelCutIsZero() {
        val calc = FuelCalculator()
        val s = EngineSample(rpm = 2500.0, mapKpa = 22.0, fuelStatus = 4, speedKmh = 80.0)
        assertEquals(0.0, calc.litersPerHour(s)!!, 0.0)
    }

    @Test
    fun mafPreferred() {
        val calc = FuelCalculator()
        assertNotNull(calc.airMassGs(EngineSample(mafGs = 10.0)))
        assertEquals(10.0, calc.airMassGs(EngineSample(mafGs = 10.0, rpm = 3000.0, mapKpa = 90.0))!!, 0.0)
    }

    @Test
    fun tripAverage() {
        val trip = Trip()
        repeat(3600) { trip.add(lph = 6.0, speedKmh = 100.0, dtSeconds = 1.0) }
        assertEquals(6.0, trip.averagePer100km!!, 0.01)
    }

    @Test
    fun displaySmootherIgnoresSingleSpikeAndIsTimeBased() {
        val d = DisplaySmoother(1.5)
        repeat(10) { d.next(6.0, 0.6) }
        // One stale pressure value gives a single 25 l/100 km spike: barely moves the display
        val spiked = d.next(25.0, 0.6)
        assertTrue(spiked < 6.5)
        // A real change gets through within a few seconds
        var v = 0.0
        repeat(8) { v = d.next(10.0, 0.6) }
        assertTrue(v > 9.0)
        // Same elapsed time, fewer samples: about the same result
        val slow = DisplaySmoother(1.5)
        repeat(10) { slow.next(6.0, 1.2) }
        var w = 0.0
        repeat(4) { w = slow.next(10.0, 1.2) }
        val fast = DisplaySmoother(1.5)
        repeat(20) { fast.next(6.0, 0.6) }
        var f = 0.0
        repeat(8) { f = fast.next(10.0, 0.6) }
        assertEquals(f, w, 0.6)
    }
}
