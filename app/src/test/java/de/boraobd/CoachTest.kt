package de.boraobd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale

class CoachTest {

    @Test
    fun idleCalmAndHunting() {
        val calm = IdleMonitor()
        for (i in 0 until 60) calm.update(800.0 + (i % 3) * 10, 0.0, 90.0)
        assertTrue(calm.verdict()!!.contains("ruhig"))

        val hunting = IdleMonitor()
        for (i in 0 until 60) hunting.update(if (i % 4 < 2) 700.0 else 950.0, 0.0, 90.0)
        assertTrue(hunting.verdict()!!.contains("Drosselklappe"))

        val cold = IdleMonitor()
        for (i in 0 until 60) cold.update(1100.0, 0.0, 40.0) // cold idle is ignored
        assertNull(cold.verdict())
    }

    @Test
    fun healthTrend() {
        val base = (0 until 12).map { HealthEntry(it * 1000L, 1000.0 * it, 2.0, 0.0, 7.0, 14.1, 12.6, 800.0, 15.0) }
        val worse = (12 until 17).map { HealthEntry(it * 1000L, 1000.0 * it, 9.0, 0.0, 7.0, 13.6, 12.3, 800.0, 45.0) }
        val all = base + worse
        assertEquals(7.0, HealthTrend.change(all, HealthValue.LTFT)!!, 0.001)
        val hints = HealthTrend.hints(all)
        assertTrue(hints.any { it.contains("Falschluft") })
        assertTrue(hints.any { it.contains("Batterie") })
        assertTrue(hints.any { it.contains("Lichtmaschine") })
        assertTrue(hints.any { it.contains("Drosselklappe") })
        assertTrue(HealthTrend.hints(base).isEmpty())
        val e = worse.first()
        assertEquals(e, HealthEntry.fromCsv(e.toCsv()))
    }

    @Test
    fun dtcHistory() {
        val h = DtcHistory()
        val ff = FreezeFrame("P0171", listOf(LiveValue(0x0C, "Drehzahl", "2300 U/min")))
        assertEquals(listOf("P0171"), h.record(listOf("P0171"), 1000, 150000.0, ff))
        assertTrue(h.record(listOf("P0171"), 2000, 150010.0, null).isEmpty())
        assertEquals(1, h.entries.first().count) // same day: not counted again
        h.record(listOf("P0171", "P0420"), 10 * 3600_000L, 150100.0, null)
        val back = DtcHistory.deserialize(h.serialize())
        assertEquals(2, back.entries.size)
        val e = back.entries.first { it.code == "P0171" }
        assertEquals(2, e.count)
        assertTrue(e.freeze.contains("2300"))
        assertEquals(10 * 3600_000L, back.lastSeenMs())
    }

    @Test
    fun oilWear() {
        val rs = listOf(
            TripRecord(100, 600, 5.0, 0.5, 1.0, 0, 60), // cold: x2
            TripRecord(200, 600, 8.0, 0.6, 1.0, 0, 90), // short: x1.5
            TripRecord(300, 600, 50.0, 3.0, 5.0, 0, 90), // normal
            TripRecord(50, 600, 99.0, 6.0, 9.0, 0, 90), // before the oil change
            TripRecord(400, 600, 30.0, 2.0, 3.0, 1, 90), // other car
        )
        val (eff, real) = OilWear.since(rs, 100, 0)
        assertEquals(10.0 + 12.0 + 50.0, eff, 0.001)
        assertEquals(63.0, real, 0.001)
    }

    @Test
    fun huReminder() {
        assertEquals(5 to 2027, Hu.parse("05.2027"))
        assertEquals(5 to 2027, Hu.parse("5/27"))
        assertNull(Hu.parse("13.2027"))
        val now = Calendar.getInstance(Locale.GERMANY).apply { set(2027, Calendar.MAY, 10, 12, 0) }.timeInMillis
        assertEquals(21, Hu.daysLeft(5, 2027, now))
        assertEquals(Level.INFO, Hu.advice(5, 2027, now)!!.level)
        assertEquals(Level.WARN, Hu.advice(4, 2027, now)!!.level)
        assertNull(Hu.advice(9, 2027, now))
    }

    @Test
    fun ecoBaseline() {
        val b = EcoBaseline()
        assertNull(b.ratio(95.0, 6.0))
        for (i in 0 until 100) b.update(95.0, 5.0)
        assertEquals(1.2, b.ratio(92.0, 6.0)!!, 0.01)
        assertEquals(5.0, b.usual(98.0)!!, 0.01)
        val back = EcoBaseline.deserialize(b.serialize())
        assertEquals(1.2, back.ratio(92.0, 6.0)!!, 0.01)
    }

    @Test
    fun tripMetaAndTaxExport() {
        val m = TripMeta(1000, 1, "Kunde Müller; Termin", "Hauptstr. 1, Wolfsburg", "Werk", 150000.0, 150012.0, 52.4, 10.7, 52.43, 10.8)
        val back = TripMeta.fromCsv(m.toCsv())!!
        assertEquals("Kunde Müller, Termin", back.purpose)
        assertEquals(150012.0, back.odoEnd!!, 0.0)
        val csv = TripMeta.taxCsv(listOf(TripRecord(1000, 1200, 12.0, 0.8, 1.4, 0)), mapOf(1000L to back))
        assertTrue(csv.lines()[1].contains("dienstlich"))
        assertTrue(csv.lines()[1].contains("150000"))
    }

    @Test
    fun routesGroupAndTimeOfDay() {
        val cal = Calendar.getInstance(Locale.GERMANY)
        fun at(day: Int, hour: Int) = cal.apply { set(2026, Calendar.DECEMBER, day, hour, 0) }.timeInMillis
        val recs = listOf(
            TripRecord(at(1, 7), 1500, 15.0, 1.0, 1.7, 0),
            TripRecord(at(2, 7), 1300, 15.2, 0.9, 1.6, 0),
            TripRecord(at(3, 16), 1800, 15.1, 1.1, 1.9, 0),
            TripRecord(at(4, 17), 1900, 15.0, 1.2, 2.0, 0),
            TripRecord(at(5, 10), 600, 4.0, 0.4, 0.7, 0), // elsewhere
        )
        val metas = recs.mapIndexed { i, r ->
            r.startMs to if (i < 4) TripMeta(r.startMs, sLat = 52.420 + i * 0.0005, sLng = 10.780, eLat = 52.300, eLng = 10.600, startAddr = "Zuhause", endAddr = "Arbeit")
            else TripMeta(r.startMs, sLat = 52.0, sLng = 10.0, eLat = 52.01, eLng = 10.01)
        }.toMap()
        val routes = Routes.group(recs, metas)
        assertEquals(1, routes.size)
        val r = routes[0]
        assertEquals(4, r.count)
        assertEquals("Zuhause → Arbeit", r.name)
        assertEquals(recs[1].startMs, r.fastest!!.first.startMs)
        val tod = r.byTimeOfDay()
        assertEquals(2, tod.size)
        assertTrue(tod[0].second < tod[1].second) // mornings faster
        assertNotNull(Routes.fromStart(routes, 52.4203, 10.7801))
        assertNull(Routes.fromStart(routes, 52.5, 10.9))
    }

    @Test
    fun ghostCurve() {
        val rows = (0..600).map { RecRow(it * 1000L, 60.0, 2000.0, null, null, null, null, 3.6, null, 3, null, null) }
        val g = GhostCurve(rows)
        assertEquals(10.0, g.totalKm, 0.01)
        assertEquals(0.6, g.totalLiters, 0.001)
        assertEquals(0.3, g.litersAt(5.0)!!, 0.001)
        assertNull(g.litersAt(11.0))
    }

    @Test
    fun budgetHeatSunShift() {
        assertNull(Budget.advice(50.0, 100.0))
        assertEquals(Level.INFO, Budget.advice(85.0, 100.0)!!.level)
        assertEquals(Level.WARN, Budget.advice(120.0, 100.0)!!.level)
        assertNull(Budget.advice(120.0, 0.0))

        val g = HeatGrid()
        repeat(6) { g.add(52.4201, 10.7801, 8.0) }
        repeat(6) { g.add(52.4202, 10.7802, 4.0) }
        repeat(2) { g.add(52.50, 10.90, 4.0) }
        val cells = g.cells()
        assertEquals(1, cells.size)
        assertEquals(6.0, cells[0].avg, 0.001)
        assertEquals(52.42, cells[0].lat, 0.002)

        val noon = Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { clear(); set(2026, Calendar.JUNE, 21, 11, 0) }.timeInMillis
        val midnight = noon + 12 * 3600_000L
        assertTrue(Sun.elevation(52.4, 10.8, noon) > 55)
        assertTrue(Sun.isNight(52.4, 10.8, midnight))
        assertFalse(Sun.isNight(52.4, 10.8, noon))

        assertEquals(0 to false, ShiftLight.leds(1200.0, 3000))
        assertEquals(5 to false, ShiftLight.leds(2250.0, 3000))
        assertEquals(10 to true, ShiftLight.leds(3100.0, 3000))
    }

    @Test
    fun perfRuns() {
        val z = PerfRun(PerfMode.ZERO_100)
        z.onSpeed(0, 0.0)
        z.onSpeed(500, 0.0)
        z.onSpeed(1000, 5.0)
        var t = 1000L
        var v = 5.0
        while (z.state != PerfRun.State.DONE && t < 60000) {
            t += 500; v += 2.0; z.onSpeed(t, v) // about 1.1 m/s², like a 75 PS car
        }
        assertEquals(24.0, z.resultS!!, 0.01) // 750 ms start, 100 km/h at 24 750 ms
        assertTrue("power ${z.maxPowerPs}", z.maxPowerPs!! in 40.0..120.0)

        val e = PerfRun(PerfMode.ELASTIC)
        e.onSpeed(0, 70.0)
        assertEquals(PerfRun.State.READY, e.state)
        e.onSpeed(1000, 78.0)
        e.onSpeed(2000, 82.0) // crosses 80 at 1500 ms
        assertEquals(PerfRun.State.RUNNING, e.state)
        var tt = 2000L
        var vv = 82.0
        while (e.state == PerfRun.State.RUNNING && tt < 60000) {
            tt += 1000; vv += 2.0; e.onSpeed(tt, vv)
        }
        assertEquals(19.5, e.resultS!!, 0.01) // 120 reached at 21 000 ms

        val q = PerfRun(PerfMode.QUARTER)
        q.onSpeed(0, 0.0)
        q.onSpeed(1000, 3.6) // start at 500 ms
        var qt = 1000L
        while (q.state == PerfRun.State.RUNNING && qt < 120000) {
            qt += 1000; q.onSpeed(qt, 36.0) // 10 m/s
        }
        assertEquals(PerfRun.State.DONE, q.state)
        assertTrue("quarter ${q.resultS}", q.resultS!! in 40.0..42.0)
    }

    @Test
    fun achievements() {
        val now = 100L * 86_400_000L
        val recs = (0 until 20).map { TripRecord(now - (40 - it * 2) * 86_400_000L, 1800, 15.0, 0.7, 1.2, 0, 90, if (it == 3) 92 else 70) }
        val a = Achievements.unlocked(AchievementInput(recs, 12.5, null, now))
        assertTrue("first" in a)
        assertTrue("km100" in a)
        assertTrue("eco5" in a) // 4.67 l/100
        assertFalse("eco45" in a)
        assertTrue("eco90" in a)
        assertTrue("sprint" in a)
        assertTrue("nofault" in a)
        assertFalse("km1000" in a)
        assertFalse("nofault" in Achievements.unlocked(AchievementInput(recs, null, now - 86_400_000L, now)))
    }

    @Test
    fun coachTexts() {
        assertEquals("10 % sparsamer als dein Schnitt", Coach.compare(5.4, 6.0))
        assertEquals("so sparsam wie sonst", Coach.compare(6.1, 6.0))
        assertEquals("2 Personen: je 1,50 €", Coach.split(3.0, 2))
    }

    @Test
    fun ecoScoreLateBraking() {
        val e = EcoScore()
        var v = 30.0
        for (i in 0 until 300) {
            val phase = i % 30
            v = when {
                phase < 5 -> v + 6 // accelerate
                phase == 6 -> v - 14 // brake hard right after
                else -> v
            }.coerceIn(0.0, 120.0)
            e.update(1.0, 2000.0, v, 90.0)
        }
        assertTrue(e.wastedBrakes >= 5)
        assertTrue(e.hints().any { it.contains("vorausschauender") })
    }

    private fun row(t: Long, lat: Double, lng: Double, lph: Double, speed: Double) =
        RecRow(t, speed, 2000.0, 50.0, 90.0, 20.0, 14.0, lph, 20.0, 3, lat, lng)

    @Test
    fun tracksAreThinnedSmoothedAndSplitAtGaps() {
        // 1 s apart, ~11 m per step north (0.0001° lat)
        val rows = (0 until 20).map { row(it * 1000L, 52.0 + it * 0.0001, 10.0, if (it == 10) 30.0 else 3.0, 50.0) } +
            row(100_000L, 52.01, 10.0, 3.0, 50.0) // after a 80 s GPS gap
        val t = Tracks.simplify(rows)
        assertTrue(t.size in 8..12) // every second point (>= 15 m)
        assertTrue(t.first().newLine)
        assertTrue(t.last().newLine) // gap starts a new line
        // the spike at sample 10 (60 l/100) is spread out by the moving average
        assertTrue(t.mapNotNull { it.per100 }.max() < 20.0)
    }

    @Test
    fun ecoScoreSurvivesRestore() {
        val a = EcoScore()
        repeat(120) { a.update(1.0, 900.0, 0.0, 90.0) } // idling
        val b = EcoScore()
        b.restore(a.serialize())
        assertEquals(a.score(), b.score())
    }
}
