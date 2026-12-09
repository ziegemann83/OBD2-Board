package de.boraobd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InsightsTest {

    @Test
    fun freezeFrameParsing() {
        assertEquals("P0171", FreezeFrames.dtc(FreezeFrames.parse("42 02 00 01 71\r\r", 0x02)))
        assertNull(FreezeFrames.dtc(FreezeFrames.parse("42 02 00 00 00", 0x02)))
        assertNull(FreezeFrames.parse("NO DATA", 0x0C))
        val rpm = FreezeFrames.parse("SEARCHING...\r42 0C 00 24 B8\r", 0x0C)!!
        assertEquals("2350 U/min", PidCatalog.format(0x0C, rpm))
        // different frame number is ignored
        assertNull(FreezeFrames.parse("42 0C 01 24 B8", 0x0C))
    }

    @Test
    fun adapterCheckDetectsClone() {
        val r = AdapterCheck.evaluate(
            "ELM327 v1.5",
            mapOf("AT@1" to "OBDII to RS232", "ATDPN" to "A5", "ATRV" to "12.4V", "ATPPS" to "00:FF F",
                "ATKW" to "1:8F 2:6B", "ATIGN" to "?", "ATRD" to "?"),
            3.0,
        )
        assertEquals(1.5, r.claimed!!, 0.0)
        assertEquals(1.3, r.realAtLeast, 0.0)
        assertEquals(listOf("ATIGN", "ATRD"), r.failed)
        assertTrue(r.lines.any { it.contains("Klon") })
        assertTrue(r.lines.any { it.contains("normal für die K-Leitung") })
    }

    @Test
    fun adapterCheckGenuine() {
        val all = AdapterCheck.COMMANDS.keys.associateWith { "OK" }
        val r = AdapterCheck.evaluate("ELM327 v1.4b", all, 12.0)
        assertTrue(r.failed.isEmpty())
        assertEquals(1.4, r.realAtLeast, 0.0)
        assertTrue(r.lines.any { it.contains("unauffällig") })
        assertNull(AdapterCheck.claimedVersion("OBDII"))
    }

    @Test
    fun gearDetection() {
        val t = Gears.BORA_APE
        assertEquals(5, Gears.detect(90.0, 2650.0, t))
        assertEquals(3, Gears.detect(50.0, 2500.0, t))
        assertEquals(1, Gears.detect(15.0, 2000.0, t))
        assertNull(Gears.detect(50.0, 900.0, t)) // clutch / coasting
        assertNull(Gears.detect(0.0, 800.0, t))
        assertEquals(4, Gears.shiftUp(3, 3000.0, 45.0, 90.0, 5))
        assertNull(Gears.shiftUp(5, 3500.0, 45.0, 90.0, 5))
        assertNull(Gears.shiftUp(2, 3000.0, 85.0, 90.0, 5)) // full load: let it rev
        assertNull(Gears.shiftUp(2, 2000.0, 45.0, 90.0, 5))
    }

    @Test
    fun demoRpmMatchesGearDetection() {
        for (v in listOf(10.0, 30.0, 50.0, 70.0, 100.0)) {
            assertTrue("v=$v", Gears.detect(v, demoRpm(v), Gears.BORA_APE) != null)
        }
    }

    @Test
    fun recRowRoundTripAndChannels() {
        val r = RecRow(1000, 90.0, 2650.0, 47.0, 88.0, 25.0, 14.1, 4.5, 18.0, 5, 52.1, 10.5)
        assertEquals(r.copy(), RecRow.fromCsv(r.toCsv()))
        assertEquals(5.0, r.per100()!!, 0.001)
        assertEquals(5.0, Channel.CONSUMPTION.get(r)!!, 0.001)
        val empty = RecRow(1, null, null, null, null, null, null, null, null, null, null, null)
        assertEquals(empty, RecRow.fromCsv(empty.toCsv()))
        assertNull(RecRow.fromCsv(RecRow.HEADER))
    }

    @Test
    fun consumptionBySpeedAndGpx() {
        val rows = (0 until 40).map { RecRow(it * 1000L, 55.0, 2000.0, 40.0, 90.0, 20.0, 14.0, 3.3, 10.0, 4, 52.0 + it * 1e-4, 10.0) } +
            (0 until 40).map { RecRow(50_000 + it * 1000L, 125.0, 3600.0, 70.0, 90.0, 20.0, 14.0, 10.0, 40.0, 5, null, null) } +
            (0 until 10).map { RecRow(100_000 + it * 1000L, 75.0, 2200.0, 45.0, 90.0, 20.0, 14.0, 4.0, 15.0, 5, null, null) }
        val bands = Recordings.consumptionBySpeed(rows)
        assertEquals(listOf(50, 120), bands.map { it.first }) // 70 band has < 30 samples
        assertEquals(6.0, bands[0].second, 0.01)
        val gpx = Recordings.gpx(rows, "Test")
        assertEquals(40, Regex("<trkpt").findAll(gpx).count())
        assertTrue(gpx.contains("1970-01-01T00:00:00Z"))
    }

    @Test
    fun mapMath() {
        assertEquals(128.0, MapMath.lngToX(0.0, 0), 1e-9)
        assertEquals(128.0, MapMath.latToY(0.0, 0), 1e-9)
        val y = MapMath.latToY(52.42, 12)
        assertEquals(52.42, MapMath.yToLat(y, 12), 1e-6)
        val z = MapMath.fitZoom(52.41, 52.43, 10.77, 10.80, 600, 400)
        assertTrue("zoom $z", z in 12..15)
        assertEquals(111.2, MapMath.distanceKm(0.0, 0.0, 1.0, 0.0), 0.2)
    }

    @Test
    fun recorderWritesAndKeepsNewest() {
        val dir = Files.createTempDirectory("rec").toFile()
        val rec = Recorder(dir, keep = 2, intervalMs = 1000)
        for (n in 1..3) {
            rec.start("fahrt_2026-12-0${n}_10-00-00.csv")
            rec.add(RecRow(1000, 50.0, 2000.0, null, null, null, null, 3.0, null, 3, null, null))
            rec.add(RecRow(1500, 51.0, 2000.0, null, null, null, null, 3.0, null, 3, null, null)) // too soon
            rec.add(RecRow(2000, 52.0, 2000.0, null, null, null, null, 3.0, null, 3, null, null))
            rec.stop()
        }
        rec.start("fahrt_demo.csv")
        rec.stop()
        val names = rec.list().map { it.name }
        assertTrue(names.contains("fahrt_demo.csv"))
        assertFalse(names.contains("fahrt_2026-12-01_10-00-00.csv")) // only the newest 2 drives are kept
        val rows = Recorder.read(File(dir, "fahrt_2026-12-03_10-00-00.csv"))
        assertEquals(listOf(50.0, 52.0), rows.map { it.speed })
        dir.deleteRecursively()
    }
}
