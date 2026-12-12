package de.boraobd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthTest {

    private fun drive(m: ThermostatMonitor, seconds: Int, coolant: (Int) -> Double, speed: Double) {
        for (t in 0 until seconds) m.update(1.0, coolant(t), speed, true)
    }

    @Test
    fun thermostatNormalWarmup() {
        val m = ThermostatMonitor()
        drive(m, 600, { 20.0 + it * 0.12 }, 60.0) // 80 °C after 500 s
        assertEquals(500.0, m.warmupS!!, 2.0)
        assertTrue(m.verdict()!!.contains("in Ordnung"))
        assertNull(m.advice())
    }

    @Test
    fun thermostatStuckOpenCoolsWhileDriving() {
        val m = ThermostatMonitor()
        drive(m, 400, { 30.0 + it * 0.15 }, 60.0) // warm at 334 s
        drive(m, 150, { 72.0 }, 110.0) // motorway: drops to 72 °C
        assertTrue(m.coolsWhileDriving)
        assertEquals(Level.WARN, m.advice()!!.level)
    }

    @Test
    fun thermostatSlowWarmup() {
        val m = ThermostatMonitor()
        drive(m, 16 * 60, { 15.0 + it * 0.05 }, 70.0) // only ~63 °C after 16 min
        assertTrue(m.slowWarmup)
        assertNotNull(m.advice())
        // warm engine at start: no warm-up verdict
        val w = ThermostatMonitor()
        drive(w, 300, { 88.0 }, 50.0)
        assertNull(w.warmupS)
        assertNull(w.verdict())
        assertEquals(88, w.maxCoolant!!.toInt())
    }

    @Test
    fun thermostatConsidersOutsideTemperature() {
        assertEquals(6.0, ThermostatMonitor.expectedWarmupMin(15.0), 0.01)
        assertEquals(11.25, ThermostatMonitor.expectedWarmupMin(0.0), 0.01)
        assertEquals(10.0, ThermostatMonitor.expectedWarmupMin(null), 0.01)
        // 12 min warm-up: long in mild weather, fine at -5 °C
        val mild = ThermostatMonitor().apply { outsideC = 15.0 }
        drive(mild, 13 * 60, { 20.0 + it * (60.0 / 720) }, 60.0)
        assertTrue(mild.verdict()!!.contains("eher lang"))
        val frost = ThermostatMonitor().apply { outsideC = -5.0 }
        drive(frost, 13 * 60, { 20.0 + it * (60.0 / 720) }, 60.0)
        assertTrue(frost.verdict()!!.contains("in Ordnung"))
        assertTrue(frost.verdict()!!.contains("-5 °C draußen"))
    }

    @Test
    fun thermostatRunsCoolAfterTwentyMinutes() {
        // like the Bora on 12.12.: warm, but never above 85-87 °C
        val m = ThermostatMonitor().apply { outsideC = 5.0 }
        drive(m, 22 * 60, { minOf(85.0, 30.0 + it * 0.08) }, 50.0)
        assertTrue(m.runsCool)
        assertTrue(m.verdict()!!.contains("höchstens 85 °C"))
        val ok = ThermostatMonitor().apply { outsideC = 5.0 }
        drive(ok, 22 * 60, { minOf(90.0, 30.0 + it * 0.08) }, 50.0)
        assertFalse(ok.runsCool)
    }

    @Test
    fun batteryRestCrankCharge() {
        val b = BatteryMonitor()
        b.update(0.5, 0.0, 12.55) // ignition on
        b.update(0.5, 0.0, 12.45) // fuel pump
        b.update(0.3, 0.0, 9.9) // cranking
        b.update(0.5, 850.0, 13.9) // running
        assertEquals(12.55, b.restV!!, 0.001)
        assertEquals(9.9, b.crankMinV!!, 0.001)
        for (i in 0 until 70) b.update(1.0, 2000.0, 14.1)
        assertEquals(14.1, b.chargeV!!, 0.001)
        val v = b.verdicts()
        assertEquals(3, v.size)
        assertTrue(v.all { it.contains("in Ordnung") })
    }

    @Test
    fun batteryWeakAndAlternator() {
        val b = BatteryMonitor()
        b.update(0.5, 0.0, 12.1)
        b.update(0.5, 0.0, 8.9)
        b.update(0.5, 900.0, 12.8)
        for (i in 0 until 70) b.update(1.0, 1800.0, 12.9)
        val v = b.verdicts()
        assertTrue(v[0].contains("halb geladen"))
        assertTrue(v[1].contains("schwach"))
        assertTrue(v[2].contains("zu wenig"))
    }

    @Test
    fun batteryNoDipWithoutCranking() {
        val b = BatteryMonitor()
        b.update(0.5, 900.0, 14.0) // connected with engine already running
        assertNull(b.restV)
        assertNull(b.crankMinV)
    }

    @Test
    fun lambdaHealthyAndLazy() {
        val ok = LambdaTest(20_000)
        for (i in 0..100) ok.add(i * 200L, 0.45 + 0.38 * kotlin.math.sin(2 * Math.PI * 0.8 * i * 0.2))
        assertTrue(ok.done(20_000))
        assertTrue(ok.result()!!.verdict.contains("normal"))

        val lazy = LambdaTest(20_000)
        for (i in 0..100) lazy.add(i * 200L, 0.45 + 0.3 * kotlin.math.sin(2 * Math.PI * 0.08 * i * 0.2))
        assertTrue(lazy.result()!!.verdict.contains("träge"))

        val lean = LambdaTest()
        for (i in 0..20) lean.add(i * 200L, 0.1)
        assertTrue(lean.result()!!.verdict.contains("mager"))
        assertNull(LambdaTest().result())
    }

    @Test
    fun shortTrips() {
        fun rec(c: Int) = TripRecord(0, 300, 3.0, 0.3, 0.5, 0, c)
        val many = List(6) { rec(60) } + List(3) { rec(90) } + listOf(rec(-1))
        assertEquals(6 to 9, ShortTrips.coldShare(many))
        assertTrue(ShortTrips.verdict(many)!!.contains("Ölwechsel"))
        assertNull(ShortTrips.verdict(List(3) { rec(60) }))
    }

    @Test
    fun ecoScore() {
        val calm = EcoScore()
        for (i in 0 until 600) calm.update(1.0, 2200.0, 80.0, 90.0)
        assertEquals(100, calm.score())
        assertTrue(calm.hints().isEmpty())

        val wild = EcoScore()
        for (i in 0 until 300) wild.update(1.0, 3600.0, 60.0 + (i % 10) * 10.0, 50.0)
        assertTrue(wild.score()!! < 50)
        assertTrue(wild.hints().any { it.contains("kalten Motor") })
        assertNull(EcoScore().apply { update(1.0, 2000.0, 50.0, 90.0) }.score())
    }

    @Test
    fun stationsAndAlarm() {
        fun st(p: Double?, d: Double, open: Boolean = true) = Station("S", "B", "", d, p, open, 0.0, 0.0)
        val list = listOf(st(1.789, 2.0), st(1.749, 5.0), st(1.749, 1.0), st(1.60, 0.5, open = false), st(null, 0.2))
        val c = Stations.cheapest(list)
        assertEquals(3, c.size)
        assertEquals(1.0, c[0].distKm, 0.0)
        assertTrue(Stations.shouldAlert(c[0], 1.75, -1, 100))
        assertFalse(Stations.shouldAlert(c[0], 1.75, 100, 100))
        assertFalse(Stations.shouldAlert(c[0], 1.70, -1, 100))
        assertFalse(Stations.shouldAlert(c[0], 0.0, -1, 100))
    }

    @Test
    fun tripRecordWithChecks() {
        val r = TripRecord(1, 2, 3.0, 0.2, 0.3, 1, 88, 74)
        assertEquals(r, TripRecord.fromCsv(r.toCsv()))
    }
}
