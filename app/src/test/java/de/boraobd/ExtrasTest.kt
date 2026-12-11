package de.boraobd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale

class ExtrasTest {

    @Test
    fun diagLogKeepsLastLinesAndCleansBreaks() {
        val log = DiagLog(maxLines = 3)
        for (i in 1..5) log.add("zeile $i\r\n>", 0)
        val lines = log.snapshot()
        assertEquals(3, lines.size)
        assertTrue(lines.last().endsWith("zeile 5⏎>"))
        assertEquals(1, log.snapshot(1).size)
        log.clear()
        assertTrue(log.snapshot().isEmpty())
    }

    @Test
    fun readinessPetrolAllComplete() {
        // A: MIL off, 0 DTC; B: 3 continuous supported, none incomplete; C: kat, evap, O2, O2 heater; D: none incomplete
        val r = ReadinessDecoder.decode(intArrayOf(0x00, 0x07, 0x65, 0x00))!!
        assertFalse(r.milOn)
        assertFalse(r.diesel)
        assertTrue(r.ready)
        val supported = r.items.filter { it.supported }.map { it.name }
        assertTrue("Katalysator" in supported)
        assertTrue("Lambdasonden" in supported)
        assertFalse("Abgasrückführung" in supported)
    }

    @Test
    fun readinessIncompleteAndMil() {
        val r = ReadinessDecoder.decode(intArrayOf(0x82, 0x07, 0x65, 0x01))!!
        assertTrue(r.milOn)
        assertEquals(2, r.dtcCount)
        assertFalse(r.ready)
        assertEquals(listOf("Katalysator"), r.incomplete.map { it.name })
        assertNull(ReadinessDecoder.decode(intArrayOf(1, 2)))
    }

    @Test
    fun vinFromKLineAndCan() {
        val v = Vin.parse("49 02 01 57 56 57 5A\r49 02 02 5A 5A 31 4A\r49 02 03 5A 31 57 30\r49 02 04 30 30 30 30\r49 02 05 31 00 00 00")
        assertEquals("WVWZZZ1JZ1W000001", v)
        assertNull(Vin.parse("NO DATA"))
        val can = "014\r0: 49 02 01 57 56 57\r1: 5A 5A 5A 31 4A 5A 31\r2: 57 30 30 30 30 30 31"
        assertEquals("WVWZZZ1JZ1W000001", Vin.parse(can))
        assertEquals("VIN:ABC", Vin.fingerprint("ABC", intArrayOf(1)))
        assertEquals("ECU:BE3EB811", Vin.fingerprint(null, intArrayOf(0xBE, 0x3E, 0xB8, 0x11)))
    }

    @Test
    fun pidCatalogFormats() {
        assertEquals("Drehzahl", PidCatalog.name(0x0C))
        assertEquals("800 U/min", PidCatalog.format(0x0C, intArrayOf(0x0C, 0x80)))
        assertEquals("90 °C", PidCatalog.format(0x05, intArrayOf(130)))
        assertEquals("-3,1 %", PidCatalog.format(0x07, intArrayOf(124)))
        assertEquals("B1S1 B1S2", PidCatalog.format(0x13, intArrayOf(0x03)))
        assertEquals("EOBD (Europa)", PidCatalog.format(0x1C, intArrayOf(6)))
        assertFalse(PidCatalog.isValue(0x20))
        assertFalse(PidCatalog.isValue(0x01))
        assertTrue(PidCatalog.isValue(0x0C))
        // too short data falls back to hex instead of crashing
        assertEquals("0C", PidCatalog.format(0x0C, intArrayOf(0x0C)))
    }

    @Test
    fun maintenanceDueAndRoundTrip() {
        val m = Maintenance.deserialize(null)
        assertEquals(4, m.items.size)
        m.items.first { it.id == "oil" }.lastDoneKm = 180000.0
        m.items.first { it.id == "belt" }.apply { lastDoneKm = 100000.0; intervalKm = 80000 }
        assertEquals(1000.0, m.remainingKm(m.items[0], 194000.0)!!, 0.01)
        val due = m.due(194700.0)
        assertEquals(listOf("belt", "oil"), due.map { it.first.id })
        assertNull(m.remainingKm(m.items.first { it.id == "air" }, 1.0))
        val back = Maintenance.deserialize(m.serialize())
        assertEquals(80000, back.items.first { it.id == "belt" }.intervalKm)
        assertEquals(180000.0, back.items.first { it.id == "oil" }.lastDoneKm!!, 0.01)
    }

    @Test
    fun accelTimerInterpolates() {
        val t = AccelTimer()
        assertEquals(AccelTimer.State.WAIT_STOP, t.state)
        assertTrue(t.onSpeed(0, 0.0))
        assertEquals(AccelTimer.State.READY, t.state)
        t.onSpeed(500, 0.0)
        assertTrue(t.onSpeed(1000, 5.0)) // start = 750 ms
        assertEquals(AccelTimer.State.RUNNING, t.state)
        t.onSpeed(10000, 90.0)
        t.onSpeed(12000, 110.0) // 100 reached at 11000 ms
        assertEquals(AccelTimer.State.DONE, t.state)
        assertEquals(10.25, t.resultS!!, 0.001)
    }

    @Test
    fun accelTimerResetsWhenStopping() {
        val t = AccelTimer()
        t.onSpeed(0, 0.0)
        t.onSpeed(1000, 20.0)
        t.onSpeed(2000, 0.0)
        assertEquals(AccelTimer.State.READY, t.state)
        assertNull(t.resultS)
    }

    @Test
    fun monthlyStatsGroupsByMonth() {
        val c = Calendar.getInstance(Locale.GERMANY).apply { set(2026, Calendar.DECEMBER, 9, 12, 0) }
        val now = c.timeInMillis
        val dec = TripRecord(now - 3600_000, 600, 10.0, 0.6, 1.05, 0)
        c.set(2026, Calendar.NOVEMBER, 15)
        val nov = TripRecord(c.timeInMillis, 600, 20.0, 1.4, 2.4, 0)
        c.set(2026, Calendar.MAY, 15)
        val tooOld = TripRecord(c.timeInMillis, 600, 50.0, 3.0, 5.0, 0)
        val stats = MonthlyStats.last(listOf(dec, nov, tooOld), now)
        assertEquals(listOf("Jul", "Aug", "Sep", "Okt", "Nov", "Dez"), stats.map { it.label })
        assertEquals(6.0, stats.last().avgPer100!!, 0.001)
        assertEquals(7.0, stats[4].avgPer100!!, 0.001)
        assertNull(stats[0].avgPer100)
    }

    @Test
    fun hourlyPricesRanking() {
        val h = HourlyPrices()
        h.add(8, 1.85); h.add(8, 1.83)
        h.add(19, 1.72); h.add(19, 1.74)
        h.add(22, 1.70) // only one sample, not ranked
        h.add(25, 1.0) // ignored
        val r = h.ranking()
        assertEquals(listOf(19, 8), r.map { it.first })
        assertEquals(1.73, r[0].second, 0.0001)
        assertEquals(5, h.samples())
        val back = HourlyPrices.deserialize(h.serialize())
        val r2 = back.ranking()
        assertEquals(r.map { it.first }, r2.map { it.first })
        assertEquals(r[0].second, r2[0].second, 0.0001)
    }

    @Test
    fun tripRecordCsvWithVehicle() {
        val r = TripRecord(1000, 60, 12.5, 0.8, 1.4, 1)
        assertEquals(r, TripRecord.fromCsv(r.toCsv()))
        val old = TripRecord.fromCsv("1000;60;12.500;0.800;1.40")!!
        assertEquals(-1, old.vehicle)
    }

    @Test
    fun demoGearModelIsPlausible() {
        assertEquals(800.0, demoRpm(0.0), 1.0)
        val cruise = demoRpm(90.0)
        assertTrue("rpm at 90 km/h: $cruise", cruise in 2400.0..2900.0)
    }

    @Test
    fun versionCompare() {
        assertEquals(listOf(0, 5, 0), Versions.parse("v0.5.0"))
        assertTrue(Versions.isNewer("v0.5.1", "0.5.0"))
        assertTrue(Versions.isNewer("v0.10.0", "0.9.3"))
        assertTrue(Versions.isNewer("1.0", "0.9.9"))
        assertFalse(Versions.isNewer("v0.5.0", "0.5.0"))
        assertFalse(Versions.isNewer("v0.5", "0.5.0"))
        assertFalse(Versions.isNewer("v0.4.1", "0.5.0"))
        assertFalse(Versions.isNewer("latest", "0.5.0"))
    }

    @Test
    fun diagLogSurvivesInFileAndRotates() {
        val dir = java.nio.file.Files.createTempDirectory("diag").toFile()
        val f = java.io.File(dir, "diagnose.log")
        val log = DiagLog(maxLines = 2)
        log.attach(f)
        repeat(5) { log.add("Zeile $it") }
        assertEquals(f, log.flush())
        // Memory keeps only 2 lines, the file keeps all of them
        assertEquals(2, log.snapshot().size)
        assertEquals(5, f.readLines().size)
        // A new session appends; an oversized file is moved aside
        val log2 = DiagLog()
        log2.attach(f, maxBytes = 10)
        log2.add("neu")
        log2.flush()
        assertTrue(java.io.File(f.path + ".1").exists())
        assertEquals(1, f.readLines().size)
        dir.deleteRecursively()
    }

    @Test
    fun apiKeyIsFoundInPlainTextAndRtf() {
        val key = "12345678-abcd-ef01-2345-6789abcdef01"
        assertEquals(key, ApiKeyFile.extract("$key\n"))
        val rtf = "{\\rtf1\\ansi\\ansicpg1252\\cocoartf2822\n{\\fonttbl\\f0\\fswiss\\fcharset0 Helvetica;}\n" +
            "\\pard\\tx560\\pardirnatural\\partightenfactor0\n\\f0\\fs24 \\cf0 ${key.uppercase()}}"
        assertEquals(key, ApiKeyFile.extract(rtf))
        assertNull(ApiKeyFile.extract("kein Schlüssel hier 1234-5678"))
        assertTrue(ApiKeyFile.matches("tankerkoenig.txt.rtf"))
        assertTrue(ApiKeyFile.matches("Tankerkoenig.txt"))
        assertFalse(ApiKeyFile.matches("diagnose_2026.txt"))
        assertEquals("…ef01", ApiKeyFile.masked(key))
    }

    @Test
    fun botTokenIsFoundInPlainTextAndRtf() {
        val tok = "123456789:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw1"
        assertEquals(tok, BotTokenFile.extract(tok + "\n"))
        assertEquals(tok, BotTokenFile.extract("{\\rtf1\\ansi {\\fonttbl\\f0 Helvetica;}\\f0 " + tok + "}"))
        assertEquals(null, BotTokenFile.extract("kein token 1234:abc"))
        assertEquals(tok, BotTokenFile.extract(tok.substring(0, 30) + "\r\n" + tok.substring(30)))
        assertTrue(BotTokenFile.matches("telegram.txt"))
        assertTrue(BotTokenFile.matches("Telegram-Bot.rtf"))
        assertFalse(BotTokenFile.matches("tankerkoenig.txt"))
        assertEquals("123456789:…aw1", BotTokenFile.masked(tok))
    }

    @Test
    fun diagLogIsCompactedButKeepsProblems() {
        val lines = ArrayList<String>()
        lines += "2026-12-11 06:50:00.000  vorher, wird weggelassen"
        lines += "2026-12-11 07:00:00.000  App gestartet"
        for (i in 0 until 50) {
            val s = String.format(Locale.US, "%02d.%03d", i / 5, (i % 5) * 200)
            lines += "2026-12-11 07:00:$s  → 010C"
            lines += "2026-12-11 07:00:$s  ← 410C1A2B"
        }
        lines += "2026-12-11 07:00:30.000  → 0105"
        lines += "2026-12-11 07:00:30.200  ← NO DATA"
        lines += "2026-12-11 07:01:00.000  FEHLER: IOException"
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.GERMANY)
        val out = DiagCompact.compact(lines.asSequence(), fmt.parse("2026-12-11 06:59:00.000")!!.time)
        assertFalse(out.any { it.contains("vorher") })
        assertTrue(out.contains("2026-12-11 07:00:30.200  ← NO DATA"))
        assertTrue(out.any { it.contains("FEHLER") })
        assertEquals(1, out.count { it.endsWith("← 410C1A2B") })
        assertTrue(out.any { it.contains("50 Abfragen ok") })
    }
}

