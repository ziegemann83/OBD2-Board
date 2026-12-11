package de.boraobd

/**
 * Pure logic without Android dependencies: parsing ELM327 replies and
 * calculating fuel consumption. Covered by unit tests.
 */
object Pid {
    const val SUPPORTED_01_20 = 0x00
    const val MONITOR_STATUS = 0x01
    const val FUEL_STATUS = 0x03
    const val COOLANT = 0x05
    const val STFT = 0x06
    const val LTFT = 0x07
    const val MAP = 0x0B
    const val RPM = 0x0C
    const val SPEED = 0x0D
    const val IAT = 0x0F
    const val MAF = 0x10
    const val THROTTLE = 0x11

    fun hex(pid: Int): String = "%02X".format(pid)
}

object Elm {
    private fun isHex(c: Char) = c in '0'..'9' || c in 'A'..'F'

    /**
     * Finds the reply line "41 <pid> ..." in a raw ELM327 answer and returns the data bytes.
     * Lines like "SEARCHING...", "BUS INIT: ...OK" or "NO DATA" are skipped.
     */
    fun parsePidReply(raw: String, pid: Int): IntArray? {
        val prefix = "41" + Pid.hex(pid)
        for (line in raw.split('\r', '\n')) {
            val l = line.replace(" ", "").trim().uppercase()
            if (l.length < prefix.length + 2 || !l.startsWith(prefix)) continue
            if (!l.all { isHex(it) }) continue
            val data = l.substring(prefix.length)
            if (data.length % 2 != 0) continue
            return IntArray(data.length / 2) { data.substring(it * 2, it * 2 + 2).toInt(16) }
        }
        return null
    }

    /** Bitmap from PID 0100 -> set of supported PIDs 0x01..0x20. */
    fun parseSupported(data: IntArray): Set<Int> {
        val result = mutableSetOf<Int>()
        for (i in 0 until minOf(32, data.size * 8)) {
            val bit = (data[i / 8] shr (7 - i % 8)) and 1
            if (bit == 1) result.add(i + 1)
        }
        return result
    }

    /** "12.6V" -> 12.6 */
    fun parseVoltage(raw: String): Double? =
        Regex("""(\d{1,2}[.,]\d)\s*V""").find(raw.uppercase())
            ?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()

    /** PID 0101: (MIL on, number of stored DTCs). */
    fun parseMil(data: IntArray): Pair<Boolean, Int>? =
        if (data.isEmpty()) null else Pair(data[0] and 0x80 != 0, data[0] and 0x7F)

    /** "01 71" -> "P0171" */
    fun decodeDtc(a: Int, b: Int): String =
        "PCBU"[a shr 6].toString() + ((a shr 4) and 3) + "%X".format(a and 0xF) + "%02X".format(b)

    /**
     * Reply to mode 03 (stored, prefix 43) or 07 (pending, prefix 47).
     * K-line: 3 codes per line; CAN: first byte is the count.
     */
    fun parseDtcReply(raw: String, responsePrefix: Int = 0x43): List<String> {
        val prefix = "%02X".format(responsePrefix)
        val result = LinkedHashSet<String>()
        for (line in raw.split('\r', '\n')) {
            val l = line.replace(" ", "").trim().uppercase()
            if (!l.startsWith(prefix) || !l.all { isHex(it) }) continue
            var data = l.substring(2)
            if (data.length % 2 != 0) continue
            if ((data.length / 2) % 2 == 1) data = data.substring(2)
            for (i in 0 until data.length / 4) {
                val a = data.substring(i * 4, i * 4 + 2).toInt(16)
                val b = data.substring(i * 4 + 2, i * 4 + 4).toInt(16)
                if (a == 0 && b == 0) continue
                result.add(decodeDtc(a, b))
            }
        }
        return result.toList()
    }

    /** Converts the data bytes of a PID to a physical value. */
    fun decode(pid: Int, d: IntArray): Double? {
        if (d.isEmpty()) return null
        fun a() = d[0].toDouble()
        fun ab() = if (d.size >= 2) d[0] * 256.0 + d[1] else null
        return when (pid) {
            Pid.FUEL_STATUS -> a()
            Pid.COOLANT, Pid.IAT -> a() - 40
            Pid.STFT, Pid.LTFT -> (a() - 128) * 100.0 / 128.0
            Pid.MAP, Pid.SPEED -> a()
            Pid.RPM -> ab()?.div(4.0)
            Pid.MAF -> ab()?.div(100.0)
            Pid.THROTTLE -> a() * 100.0 / 255.0
            else -> null
        }
    }
}

data class EngineSample(
    val rpm: Double? = null,
    val speedKmh: Double? = null,
    val mapKpa: Double? = null,
    val iatC: Double? = null,
    val mafGs: Double? = null,
    val stftPct: Double? = null,
    val ltftPct: Double? = null,
    val fuelStatus: Int? = null,
    val throttlePct: Double? = null,
    val coolantC: Double? = null,
    val voltage: Double? = null,
    val milOn: Boolean? = null,
    val dtcCount: Int? = null,
    /** Lambda probe before the catalyst in volts (only during the lambda test). */
    val o2Volts: Double? = null,
)

/**
 * Fuel consumption for petrol engines.
 * With MAF sensor: air mass comes directly from the car.
 * Without (e.g. Bora 1.4 16V APE): speed-density from intake manifold pressure.
 */
class FuelCalculator(
    var displacementL: Double = 1.390,
    var volumetricEfficiency: Double = 0.80,
    var calibration: Double = 1.0,
) {
    companion object {
        const val AFR_PETROL = 14.7
        const val PETROL_DENSITY_G_PER_L = 745.0
        const val R_AIR = 287.05
    }

    fun airMassGs(s: EngineSample): Double? {
        s.mafGs?.let { return it }
        val rpm = s.rpm ?: return null
        val map = s.mapKpa ?: return null
        val tempK = (s.iatC ?: 25.0) + 273.15
        val volumeM3 = displacementL / 1000.0
        val kgPerS = map * 1000.0 * volumeM3 * volumetricEfficiency * (rpm / 120.0) / (R_AIR * tempK)
        return kgPerS * 1000.0
    }

    /** Overrun fuel cut: ECU in "open loop (decel)", high rpm, throttle closed. */
    fun isFuelCut(s: EngineSample): Boolean {
        val rpm = s.rpm ?: return false
        if (rpm < 1200) return false
        val closed = when {
            s.mapKpa != null -> s.mapKpa < 33
            s.throttlePct != null -> s.throttlePct < 3
            else -> false
        }
        return closed && (s.fuelStatus == null || s.fuelStatus == 4)
    }

    fun litersPerHour(s: EngineSample): Double? {
        if (s.rpm != null && s.rpm < 300) return 0.0 // engine off
        if (isFuelCut(s)) return 0.0
        val air = airMassGs(s) ?: return null
        val trim = 1.0 + ((s.stftPct ?: 0.0) + (s.ltftPct ?: 0.0)) / 100.0
        val fuelGs = air / AFR_PETROL * trim * calibration
        return fuelGs * 3600.0 / PETROL_DENSITY_G_PER_L
    }

    /** l/100 km; null when standing still (then l/h is shown). */
    fun litersPer100km(lph: Double, speedKmh: Double?): Double? =
        if (speedKmh == null || speedKmh < 5) null else lph / speedKmh * 100.0
}

/** Trip totals: integrates liters and kilometers over time. */
class Trip(var liters: Double = 0.0, var km: Double = 0.0) {
    fun add(lph: Double, speedKmh: Double, dtSeconds: Double) {
        if (dtSeconds <= 0 || dtSeconds > 10) return // ignore gaps (reconnect)
        liters += lph * dtSeconds / 3600.0
        km += speedKmh * dtSeconds / 3600.0
    }

    val averagePer100km: Double?
        get() = if (km < 0.5) null else liters / km * 100.0

    fun reset() {
        liters = 0.0; km = 0.0
    }
}

/**
 * Smoothing for the big consumption number. A median of the last three values first throws out
 * single outliers (one stale pressure value during a quick blip of the throttle), then a
 * time-based exponential average with [tauS] seconds keeps the display calm. Being time-based,
 * it behaves the same whether a new value comes every 0.6 s or every 1.2 s.
 */
class DisplaySmoother(private val tauS: Double = 1.5) {
    private val last = ArrayDeque<Double>()
    private var value: Double? = null

    fun next(x: Double, dtS: Double): Double {
        last.addLast(x)
        while (last.size > 3) last.removeFirst()
        val m = if (last.size < 3) x else last.sorted()[1]
        val prev = value
        val v = if (prev == null) m else {
            val a = 1.0 - kotlin.math.exp(-dtS.coerceIn(0.0, 10.0) / tauS)
            prev + a * (m - prev)
        }
        value = v
        return v
    }

    fun reset() {
        last.clear()
        value = null
    }
}

/** Exponential smoothing so the display does not jump around. */
class Smoother(private val alpha: Double = 0.35) {
    private var value: Double? = null
    fun next(x: Double): Double {
        val v = value?.let { it + alpha * (x - it) } ?: x
        value = v
        return v
    }
    fun reset() { value = null }
}
