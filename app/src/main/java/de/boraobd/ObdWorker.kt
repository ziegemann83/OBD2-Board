package de.boraobd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

enum class Request { READ_DTC, CLEAR_DTC }

data class DtcResult(
    val stored: List<String> = emptyList(),
    val pending: List<String> = emptyList(),
    val milOn: Boolean? = null,
    val cleared: Boolean = false,
    val error: String? = null,
)

interface ObdListener {
    fun onStatus(text: String, connected: Boolean)
    fun onSample(sample: EngineSample)
    fun onDtc(result: DtcResult)
}

/** Data source: real adapter or demo. Runs in its own thread. */
abstract class DataSource(name: String) : Thread(name) {
    @Volatile
    var running = true
    protected val requests = ConcurrentLinkedQueue<Request>()

    fun request(r: Request) {
        requests.add(r)
    }

    fun shutdown() {
        running = false
        interrupt()
    }
}

/** ELM327 over classic Bluetooth (SPP), e.g. Ricokey / cheap ELM327 clones. */
class ElmBluetoothSource(
    private val adapter: BluetoothAdapter,
    private val address: String,
    private val listener: ObdListener,
) : DataSource("obd-bt") {

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    private var socket: BluetoothSocket? = null

    override fun run() {
        while (running) {
            try {
                session()
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                if (!running) break
                listener.onStatus("${e.message ?: e.javaClass.simpleName} – neuer Versuch in 5 s", false)
            } finally {
                closeSocket()
            }
            try {
                Thread.sleep(5000)
            } catch (e: InterruptedException) {
                break
            }
        }
        closeSocket()
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        socket = null
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice): BluetoothSocket {
        try {
            adapter.cancelDiscovery()
        } catch (_: SecurityException) {
        }
        val attempts = listOf<() -> BluetoothSocket>(
            { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            {
                // Fallback for ELM327 clones without a proper SDP record
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 1) as BluetoothSocket
            },
        )
        var last: Exception? = null
        for (create in attempts) {
            try {
                val s = create()
                s.connect()
                return s
            } catch (e: Exception) {
                last = e
            }
        }
        throw IOException("Adapter nicht erreichbar (Zündung an? Gekoppelt?)", last)
    }

    private fun command(cmd: String, timeoutMs: Long = 4000): String {
        val s = socket ?: throw IOException("Nicht verbunden")
        val input = s.inputStream
        val output = s.outputStream
        while (input.available() > 0) input.read()
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (input.available() > 0) {
                val c = input.read()
                if (c < 0) throw IOException("Verbindung getrennt")
                if (c == '>'.code) break
                sb.append(c.toChar())
            } else {
                if (System.currentTimeMillis() > deadline) throw IOException("Keine Antwort auf $cmd")
                Thread.sleep(5)
            }
        }
        return sb.toString()
    }

    private fun isError(raw: String) =
        raw.contains("UNABLE") || raw.contains("ERROR") || raw.contains("STOPPED") || raw.contains("?")

    private fun readDtc(supported: Set<Int>, cleared: Boolean): DtcResult {
        val raw03 = command("03", 10000)
        if (isError(raw03)) return DtcResult(error = "Fehlerspeicher nicht lesbar: ${raw03.trim()}")
        val stored = Elm.parseDtcReply(raw03, 0x43)
        val pending = try {
            Elm.parseDtcReply(command("07", 6000), 0x47)
        } catch (e: IOException) {
            emptyList()
        }
        val mil = if (Pid.MONITOR_STATUS in supported) {
            Elm.parsePidReply(command("0101"), Pid.MONITOR_STATUS)?.let { Elm.parseMil(it)?.first }
        } else null
        return DtcResult(stored, pending, mil, cleared)
    }

    private fun handleRequests(supported: Set<Int>) {
        while (true) {
            val r = requests.poll() ?: return
            when (r) {
                Request.READ_DTC -> listener.onDtc(readDtc(supported, cleared = false))
                Request.CLEAR_DTC -> {
                    val raw = command("04", 10000)
                    if (raw.replace(" ", "").contains("44")) {
                        listener.onDtc(readDtc(supported, cleared = true))
                    } else {
                        listener.onDtc(DtcResult(error = "Löschen abgelehnt (Motor aus, Zündung an?): ${raw.trim()}"))
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun session() {
        listener.onStatus("Verbinde mit Adapter …", false)
        val device = adapter.getRemoteDevice(address)
        socket = connect(device)

        listener.onStatus("Adapter verbunden, initialisiere …", false)
        command("ATZ", 5000)
        Thread.sleep(500)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATSP0")) command(c)

        listener.onStatus("Suche Motorsteuergerät (K-Leitung, dauert etwas) …", false)
        val reply = command("0100", 20000)
        val bitmap = Elm.parsePidReply(reply, Pid.SUPPORTED_01_20)
            ?: throw IOException("Motorsteuergerät antwortet nicht (Zündung an?)")
        val supported = Elm.parseSupported(bitmap)

        val airPid = when {
            Pid.MAF in supported -> Pid.MAF
            Pid.MAP in supported -> Pid.MAP
            else -> throw IOException("Auto liefert weder Luftmasse noch Saugrohrdruck")
        }
        val fast = listOf(Pid.RPM, airPid, Pid.SPEED).filter { it in supported }
        val slow = listOf(Pid.IAT, Pid.STFT, Pid.LTFT, Pid.FUEL_STATUS, Pid.COOLANT, Pid.THROTTLE)
            .filter { it in supported }

        listener.onStatus(
            "Verbunden · Methode: " + if (airPid == Pid.MAF) "Luftmasse (MAF)" else "Saugrohrdruck (MAP)",
            true,
        )

        val values = HashMap<Int, Double>()
        var voltage: Double? = null
        var mil: Pair<Boolean, Int>? = null
        var cycle = 0
        var failures = 0
        while (running) {
            handleRequests(supported)
            val pids = ArrayList(fast)
            if (slow.isNotEmpty()) pids.add(slow[cycle % slow.size])
            for (pid in pids) {
                val raw = command("01" + Pid.hex(pid))
                val data = Elm.parsePidReply(raw, pid)
                val v = data?.let { Elm.decode(pid, it) }
                if (v != null) {
                    values[pid] = v
                    failures = 0
                } else if (isError(raw)) {
                    failures++
                }
            }
            if (failures > 6) throw IOException("Verbindung zum Steuergerät verloren")
            if (cycle % 15 == 0) voltage = Elm.parseVoltage(command("ATRV")) ?: voltage
            if (cycle % 40 == 0 && Pid.MONITOR_STATUS in supported) {
                Elm.parsePidReply(command("0101"), Pid.MONITOR_STATUS)?.let { mil = Elm.parseMil(it) }
            }
            cycle++

            listener.onSample(
                EngineSample(
                    rpm = values[Pid.RPM],
                    speedKmh = values[Pid.SPEED],
                    mapKpa = values[Pid.MAP],
                    iatC = values[Pid.IAT],
                    mafGs = values[Pid.MAF],
                    stftPct = values[Pid.STFT],
                    ltftPct = values[Pid.LTFT],
                    fuelStatus = values[Pid.FUEL_STATUS]?.toInt(),
                    throttlePct = values[Pid.THROTTLE],
                    coolantC = values[Pid.COOLANT],
                    voltage = voltage,
                    milOn = mil?.first,
                    dtcCount = mil?.second,
                ),
            )
        }
    }
}

/** Demo without car: simulated drive (accelerate, cruise, overrun, idle). */
class DemoSource(private val listener: ObdListener) : DataSource("obd-demo") {
    private var demoCodes = listOf("P0171", "P0420")

    override fun run() {
        listener.onStatus("Demo-Modus (simulierte Fahrt, wird nicht gespeichert)", true)
        var t = 0.0
        while (running) {
            while (true) {
                when (requests.poll() ?: break) {
                    Request.READ_DTC -> listener.onDtc(DtcResult(demoCodes, emptyList(), demoCodes.isNotEmpty()))
                    Request.CLEAR_DTC -> {
                        demoCodes = emptyList()
                        listener.onDtc(DtcResult(cleared = true, milOn = false))
                    }
                }
            }
            val phase = t % 60
            val speed: Double
            val map: Double
            var fuelStatus = 2
            when {
                phase < 10 -> { speed = phase * 9; map = 85.0 }          // accelerate
                phase < 35 -> { speed = 90.0; map = 50.0 }               // cruise
                phase < 45 -> { speed = 90 - (phase - 35) * 8; map = 22.0; fuelStatus = 4 } // overrun
                else -> { speed = 0.0; map = 34.0 }                       // idle
            }
            val rpm = if (speed < 1) 820.0 else 1200 + speed * 25
            listener.onSample(
                EngineSample(
                    rpm = rpm, speedKmh = speed, mapKpa = map, iatC = 28.0,
                    stftPct = 1.5, ltftPct = 2.3, fuelStatus = fuelStatus,
                    coolantC = minOf(90.0, 40 + t), voltage = 14.1,
                    milOn = demoCodes.isNotEmpty(), dtcCount = demoCodes.size,
                ),
            )
            try {
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                break
            }
            t += 0.25
        }
    }
}
