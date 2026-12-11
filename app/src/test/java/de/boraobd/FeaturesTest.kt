package de.boraobd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class FeaturesTest {
    // ---- Fault codes ----

    @Test
    fun dtcKline() {
        val codes = Elm.parseDtcReply("43 01 71 03 00 01 33\r43 04 20 00 00 00 00\r", 0x43)
        assertEquals(listOf("P0171", "P0300", "P0133", "P0420"), codes)
    }

    @Test
    fun dtcNone() {
        assertTrue(Elm.parseDtcReply("43 00 00 00 00 00 00\r", 0x43).isEmpty())
        assertTrue(Elm.parseDtcReply("NO DATA\r", 0x43).isEmpty())
    }

    @Test
    fun dtcCanWithCount() {
        assertEquals(listOf("P0171"), Elm.parseDtcReply("43 01 01 71\r", 0x43))
    }

    @Test
    fun dtcLetters() {
        assertEquals("C0035", Elm.decodeDtc(0x40, 0x35))
        assertEquals("U0100", Elm.decodeDtc(0xC1, 0x00))
        assertEquals("P1570", Elm.decodeDtc(0x15, 0x70))
    }

    @Test
    fun mil() {
        assertEquals(Pair(true, 2), Elm.parseMil(intArrayOf(0x82, 0, 0, 0)))
        assertEquals(Pair(false, 0), Elm.parseMil(intArrayOf(0x00)))
    }

    @Test
    fun dtcTexts() {
        assertTrue(DtcInfo.describe("P0171").contains("mager"))
        assertTrue(DtcInfo.describe("P1234").contains("Herstellerspezifisch"))
        assertTrue(DtcInfo.describe("P0399").contains("Zündung"))
    }

    // ---- Trips ----

    @Test
    fun tripStartsAndEnds() {
        val t = TripTracker(engineOffTimeoutMs = 60_000)
        var now = 1_000_000L
        assertNull(t.update(now, 800.0, 1.0, 0.0, 0.0, 1.8))
        repeat(600) { now += 1000; t.update(now, 2500.0, 6.0, 100.0, 1.0, 1.8) } // 10 min at 100 km/h
        assertTrue(t.active)
        assertEquals(16.7, t.km, 0.1)
        assertNull(t.update(now + 1000, 0.0, 0.0, 0.0, 1.0, 1.8))
        val rec = t.checkTimeout(now + 70_000)!!
        assertFalse(t.active)
        assertEquals(6.0, rec.avgPer100!!, 0.01)
        assertEquals(1.0 * 1.8, rec.cost, 0.01)
    }

    @Test
    fun shortTripDiscarded() {
        val t = TripTracker(minKm = 0.2)
        t.update(0, 800.0, 1.0, 0.0, 0.0, 1.8)
        t.update(1000, 800.0, 1.0, 0.0, 1.0, 1.8)
        assertNull(t.finish())
    }

    @Test
    fun tripStateRoundTrip() {
        val t = TripTracker()
        t.update(5000, 2000.0, 5.0, 50.0, 0.0, 1.8)
        t.update(6000, 2000.0, 5.0, 50.0, 1.0, 1.8)
        val copy = TripTracker()
        copy.restoreState(t.saveState())
        assertTrue(copy.active)
        assertEquals(t.km, copy.km, 1e-9)
        assertEquals(5000L, copy.startMs)
    }

    @Test
    fun csvRoundTrip() {
        val r = TripRecord(1_700_000_000_000, 1800, 23.4, 1.6, 2.9)
        assertEquals(r.copy(), TripRecord.fromCsv(r.toCsv()))
        assertNull(TripRecord.fromCsv(TripRecord.CSV_HEADER))
    }

    @Test
    fun summary() {
        val list = listOf(TripRecord(100, 60, 10.0, 0.6, 1.0), TripRecord(200, 60, 30.0, 2.2, 3.0))
        val s = TripStats.summarize(list)
        assertEquals(2, s.trips)
        assertEquals(7.0, s.avgPer100!!, 0.01)
        assertEquals(1, TripStats.summarize(list, fromMs = 150).trips)
    }

    @Test
    fun weekStartsMonday() {
        // Thu 2026-12-10 13:00 Berlin
        val wed = 1_796_904_000_000L
        val start = TripStats.startOfWeek(wed)
        assertTrue(start <= wed && wed - start < 7 * 86_400_000L)
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = start
        assertEquals(java.util.Calendar.MONDAY, c.get(java.util.Calendar.DAY_OF_WEEK))
    }

    // ---- Tank ----

    @Test
    fun rangeAndCalibration() {
        val tank = FuelTank(tankSizeL = 55.0)
        assertNull(tank.rangeKm(7.0))
        assertNull(tank.refuel(40.0, 1.0)) // first fill: only start point
        tank.add(35.0, 500.0)
        assertEquals((55.0 - 35.0) / 7.0 * 100.0, tank.rangeKm(9.0)!!, 0.1)
        val suggestion = tank.refuel(38.5, 1.0)!!
        assertEquals(1.10, suggestion, 0.001)
        assertEquals(0.0, tank.usedL, 0.0)
    }

    // ---- Advisor ----

    @Test
    fun warnings() {
        assertEquals(Level.ALARM, Advisor.warning(EngineSample(milOn = true, dtcCount = 1))!!.level)
        assertEquals(Level.ALARM, Advisor.warning(EngineSample(coolantC = 108.0, rpm = 900.0))!!.level)
        assertEquals(Level.ALARM, Advisor.warning(EngineSample(coolantC = 50.0, rpm = 3500.0))!!.level)
        assertEquals(Level.INFO, Advisor.warning(EngineSample(coolantC = 50.0, rpm = 1500.0))!!.level)
        assertNull(Advisor.warning(EngineSample(coolantC = 90.0, rpm = 900.0, stftPct = 5.0, ltftPct = 10.0, fuelStatus = 2)))
        val lean = Advisor.warning(EngineSample(coolantC = 90.0, rpm = 900.0, stftPct = 5.0, ltftPct = 10.0, fuelStatus = 2), mixture = true)!!
        assertEquals(Level.WARN, lean.level)
        assertTrue(lean.text.contains("mager"))
        assertNull(Advisor.warning(EngineSample(coolantC = 90.0, rpm = 900.0, stftPct = 1.0, ltftPct = 2.0, voltage = 14.0)))
        assertEquals(Level.ALARM, Advisor.warning(EngineSample(rpm = 2000.0, voltage = 12.6), chargeLow = true)!!.level)
        assertNull(Advisor.warning(EngineSample(coolantC = 90.0, rpm = 800.0, voltage = 12.8)))
    }

    @Test
    fun tips() {
        assertNotNull(Advisor.tip(EngineSample(rpm = 3200.0, mapKpa = 45.0, speedKmh = 60.0, coolantC = 90.0), false))
        assertNull(Advisor.tip(EngineSample(rpm = 3200.0, mapKpa = 90.0, speedKmh = 60.0), false))
        assertTrue(Advisor.tip(EngineSample(), true)!!.contains("Schub"))
    }

    // ---- Fuel price ----

    @Test
    fun weeklyPrice() {
        val h = PriceHistory()
        h.add(100, 1.70)
        h.add(100, 1.80) // day 100: 1.75
        h.add(105, 1.85)
        h.add(90, 2.50) // too old
        assertEquals(1.80, h.weeklyAverage(106)!!, 1e-9)
        assertEquals(2, h.daysWithData(106))
        val copy = PriceHistory.deserialize(h.serialize())
        assertEquals(1.80, copy.weeklyAverage(106)!!, 1e-6)
        assertNull(PriceHistory().weeklyAverage(106))
    }

    @Test
    fun stationAverageFiltersClosed() {
        assertEquals(1.80, PriceHistory.stationAverage(listOf(1.79, 1.81, 0.0, Double.NaN))!!, 1e-9)
        assertNull(PriceHistory.stationAverage(emptyList()))
    }

    @Test
    fun epochDayLocal() {
        val tz = TimeZone.getTimeZone("Europe/Berlin")
        // 2026-12-10 23:30 Berlin = 22:30 UTC
        val ms = 1_796_941_800_000L
        assertEquals(PriceHistory.epochDay(ms - 3_600_000L, tz), PriceHistory.epochDay(ms, tz))
    }

    @Test
    fun chargeWarningIgnoresIdleWinterLoadAndShortDips() {
        val w = ChargeWatch()
        // 12.8 V at idle for a minute: normal with lights and heater on
        for (t in 0..60) assertFalse(w.update(780.0, 12.8, t * 1000L))
        // Driving at 12.8 V: warns only after 30 s
        val d = ChargeWatch()
        assertFalse(d.update(2200.0, 12.8, 0))
        assertFalse(d.update(2200.0, 12.8, 29_000))
        assertTrue(d.update(2200.0, 12.8, 30_000))
        // Recovers as soon as it charges again
        assertFalse(d.update(2200.0, 13.9, 31_000))
        // Idle really low (12.3 V) for 30 s: warns
        val i = ChargeWatch()
        assertFalse(i.update(760.0, 12.3, 0))
        assertTrue(i.update(760.0, 12.3, 30_000))
        // Engine off never warns
        assertFalse(ChargeWatch().update(0.0, 12.0, 100_000))
    }
}
