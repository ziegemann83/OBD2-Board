package de.boraobd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosisTest {
    /** Feeds [s] seconds of warm closed-loop data with the given total trim. */
    private fun MixtureMap.feed(zone: LoadZone, trim: Double, s: Int) = repeat(s) {
        when (zone) {
            LoadZone.IDLE -> add(1.0, 800.0, 0.0, 30.0, 3.0, 0.0, trim, 2, 90.0)
            LoadZone.PART -> add(1.0, 2200.0, 60.0, 50.0, 20.0, 0.0, trim, 2, 90.0)
            LoadZone.HIGH -> add(1.0, 3500.0, 90.0, 90.0, 80.0, 0.0, trim, 2, 90.0)
        }
    }

    @Test
    fun zones() {
        assertEquals(LoadZone.IDLE, MixtureMap.zone(800.0, 0.0, 30.0, null))
        assertEquals(LoadZone.PART, MixtureMap.zone(2200.0, 60.0, 50.0, null))
        assertEquals(LoadZone.HIGH, MixtureMap.zone(3500.0, 90.0, 85.0, null))
        assertNull(MixtureMap.zone(2500.0, 80.0, 22.0, null)) // overrun
    }

    @Test
    fun leanOnlyAtIdleMeansVacuumLeak() {
        val m = MixtureMap()
        m.feed(LoadZone.IDLE, 14.0, 200)
        m.feed(LoadZone.PART, 2.0, 300)
        val f = m.finding()!!
        assertTrue(f.title.contains("Falschluft"))
        assertEquals(Severity.HINT, f.severity)
    }

    @Test
    fun leanEverywhereMeansFuelSupply() {
        val m = MixtureMap()
        m.feed(LoadZone.IDLE, 12.0, 200)
        m.feed(LoadZone.PART, 16.0, 300)
        assertTrue(m.finding()!!.title.contains("zu wenig Kraftstoff"))
        assertEquals(Severity.WARN, m.finding()!!.severity)
    }

    @Test
    fun richEverywhereAndHealthyAndColdIgnored() {
        val rich = MixtureMap()
        rich.feed(LoadZone.IDLE, -11.0, 200)
        rich.feed(LoadZone.PART, -10.0, 300)
        assertTrue(rich.finding()!!.title.contains("zu fett"))

        val ok = MixtureMap()
        ok.feed(LoadZone.IDLE, 2.0, 200)
        ok.feed(LoadZone.PART, -1.0, 300)
        assertEquals(Severity.OK, ok.finding()!!.severity)

        val cold = MixtureMap()
        repeat(500) { cold.add(1.0, 800.0, 0.0, 30.0, 3.0, 0.0, 20.0, 2, 50.0) }
        assertNull(cold.finding())
    }

    @Test
    fun mixtureSurvivesSaving() {
        val m = MixtureMap()
        m.feed(LoadZone.IDLE, 10.0, 200)
        val n = MixtureMap.deserialize(m.serialize())
        assertEquals(10.0, n.value(LoadZone.IDLE)!!, 0.01)
    }

    @Test
    fun coolantJumpsAndNeverWarm() {
        val c = CoolantSensorCheck()
        listOf(80.0, 81.0, 60.0, 82.0, 83.0).forEach { c.update(1.0, it, 20.0, 50.0) }
        assertTrue(c.finding()!!.title.contains("springt"))

        val cold = CoolantSensorCheck()
        repeat(20 * 60) { cold.update(1.0, 40.0 + it / 60.0, 10.0, 80.0) } // creeps up to 60 °C
        val f = cold.finding()!!
        assertEquals(Severity.WARN, f.severity)
        assertTrue(f.title.contains("nicht warm"))

        val fine = CoolantSensorCheck()
        repeat(15 * 60) { fine.update(1.0, minOf(90.0, 20.0 + it / 5.0), 15.0, 80.0) }
        assertEquals(Severity.OK, fine.finding()!!.severity)
    }

    @Test
    fun faultCodeExplainedWithFreezeFrame() {
        val freeze = FreezeFrame(
            "P0302",
            listOf(
                LiveValue(0x05, "Kühlmittel", "35 °C"),
                LiveValue(0x0C, "Drehzahl", "2400 U/min"),
                LiveValue(0x0D, "Geschwindigkeit", "60 km/h"),
                LiveValue(0x04, "Motorlast", "75 %"),
            ),
        )
        val ctx = DtcKnowledge.context(freeze)!!
        assertTrue(ctx.contains("kaltem Motor (35 °C)"))
        assertTrue(ctx.contains("unter Last"))
        val text = DtcKnowledge.explain("P0302", freeze, null, null)
        assertTrue(text.contains("Zylinder 2"))
        assertTrue(text.contains("Zündkabel oder Kerzen"))
        assertNull(DtcKnowledge.advice("P9999"))
    }
}
