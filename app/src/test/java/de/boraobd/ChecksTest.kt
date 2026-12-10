package de.boraobd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecksTest {
    @Test
    fun fanCycleDetectedWhileStanding() {
        val f = FanCheck()
        (90..100).forEach { f.update(it.toDouble(), 0.0, 800.0) }
        assertNull(f.cycleAtC)
        f.update(97.0, 0.0, 800.0) // drops: fan running
        assertEquals(100.0, f.cycleAtC!!, 0.01)
        assertEquals(Severity.OK, f.finding()!!.severity)
    }

    @Test
    fun fanAlarmOnlyOnceAndNotWhileDriving() {
        val f = FanCheck()
        (100..115).forEach { f.update(it.toDouble(), 80.0, 2500.0) } // driving: ignored
        assertFalse(f.alarm)
        val starts = (100..115).count { f.update(it.toDouble(), 0.0, 800.0) }
        assertEquals(1, starts)
        assertEquals(Severity.WARN, f.finding()!!.severity)
    }

    @Test
    fun misfireDipsCounted() {
        val m = MisfireWatch()
        // 3 minutes of warm idle around 800 rpm, a short dip every 20 s
        repeat(180) { i -> m.update(1.0, if (i % 20 == 10) 680.0 else 800.0 + (i % 3) * 5, 0.0, 90.0) }
        assertEquals(9, m.dips)
        assertEquals(3.0, m.rate()!!, 0.1)
        assertEquals(Severity.WARN, MisfireWatch.finding(listOf(m.rate()!!), null)!!.severity)

        val calm = MisfireWatch()
        repeat(180) { i -> calm.update(1.0, 800.0 + (i % 5) * 8, 0.0, 90.0) }
        assertEquals(0, calm.dips)
        assertEquals(Severity.OK, MisfireWatch.finding(listOf(calm.rate()!!), null)!!.severity)
        assertNull(MisfireWatch().rate()) // not enough idle
    }

    @Test
    fun speedoComparesSteadyDrivingOnly() {
        val s = SpeedoCheck()
        repeat(200) { s.add(1.0, 103.0, 100.0) }
        repeat(50) { i -> s.add(1.0, if (i % 2 == 0) 60.0 else 90.0, 70.0) } // not steady: ignored
        assertEquals(3.0, s.deviationPct()!!, 0.1)
        assertEquals(Severity.HINT, s.finding()!!.severity)
        val back = SpeedoCheck.deserialize(s.serialize())
        assertEquals(3.0, back.deviationPct()!!, 0.1)
        assertNull(SpeedoCheck().deviationPct())
    }

    @Test
    fun winterStartForecast() {
        val good = ColdStart(0, 12.6, 10.4, 10.0)
        assertEquals(9.95, WinterStart.predictCrankV(good, 0.0), 0.01)
        assertEquals(Severity.OK, WinterStart.finding(good, null)!!.severity)

        val weak = ColdStart(0, 12.3, 9.8, 8.0)
        val f = WinterStart.finding(weak, -6.0)!!
        assertEquals(Severity.WARN, f.severity) // 9.8 - 0.045*14 = 9.17 V
        assertTrue(f.detail.contains("Vorhersage"))
        assertTrue(f.detail.contains("nicht ganz voll"))
        assertEquals(weak, ColdStart.deserialize(weak.serialize()))
    }
}
