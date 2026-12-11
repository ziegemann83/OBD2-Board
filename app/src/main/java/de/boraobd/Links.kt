package de.boraobd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** A byte connection to an ELM327 adapter. */
interface ElmLink {
    val inputStream: InputStream
    val outputStream: OutputStream
    fun close()
}

/** How the adapter is connected. */
enum class AdapterType(val label: String) {
    CLASSIC("Bluetooth (klassisch)"),
    WIFI("WLAN"),
    BLE("Bluetooth LE"),
}

// ---------- Classic Bluetooth (SPP) ----------

class ClassicLink private constructor(private val socket: BluetoothSocket) : ElmLink {
    override val inputStream: InputStream get() = socket.inputStream
    override val outputStream: OutputStream get() = socket.outputStream
    override fun close() = socket.close()

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        @SuppressLint("MissingPermission")
        fun open(adapter: BluetoothAdapter, address: String, log: DiagLog): ClassicLink {
            val device = adapter.getRemoteDevice(address)
            try {
                adapter.cancelDiscovery()
            } catch (_: SecurityException) {
            }
            val secure = "SPP sicher" to { device.createRfcommSocketToServiceRecord(SPP_UUID) }
            val insecure = "SPP unsicher" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) }
            // Not paired: first try without pairing (many ELM327 clones allow it), then the
            // secure way, which makes Android ask for the PIN and pair.
            val bonded = try {
                device.bondState == BluetoothDevice.BOND_BONDED
            } catch (_: SecurityException) {
                true
            }
            log.add(if (bonded) "Adapter ist gekoppelt" else "Adapter ist nicht gekoppelt – versuche ohne Koppeln")
            val attempts = listOf<Pair<String, () -> BluetoothSocket>>(
                if (bonded) secure else insecure,
                if (bonded) insecure else secure,
                "Kanal 1" to {
                    // Fallback for ELM327 clones without a proper SDP record
                    val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    m.invoke(device, 1) as BluetoothSocket
                },
            )
            var last: Exception? = null
            for ((name, create) in attempts) {
                try {
                    val s = create()
                    s.connect()
                    log.add("Bluetooth verbunden ($name)")
                    return ClassicLink(s)
                } catch (e: Exception) {
                    log.add("Bluetooth $name fehlgeschlagen: ${e.message}")
                    last = e
                }
            }
            throw IOException("Adapter nicht erreichbar (Zündung an? Gekoppelt?)", last)
        }
    }
}

// ---------- WLAN (TCP, usually 192.168.0.10:35000) ----------

class WifiLink private constructor(private val socket: Socket) : ElmLink {
    override val inputStream: InputStream get() = socket.getInputStream()
    override val outputStream: OutputStream get() = socket.getOutputStream()
    override fun close() = socket.close()

    companion object {
        const val DEFAULT = "192.168.0.10:35000"

        fun parse(hostPort: String): Pair<String, Int> {
            val t = hostPort.trim().ifEmpty { DEFAULT }
            val i = t.lastIndexOf(':')
            return if (i > 0) t.substring(0, i) to (t.substring(i + 1).toIntOrNull() ?: 35000) else t to 35000
        }

        fun open(ctx: Context, hostPort: String, log: DiagLog): WifiLink {
            val (host, port) = parse(hostPort)
            // The adapter's WLAN has no internet; Android would otherwise route via another network.
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            val wifi = cm?.allNetworks?.firstOrNull { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            val socket = wifi?.socketFactory?.createSocket() ?: Socket()
            try {
                socket.connect(InetSocketAddress(host, port), 6000)
            } catch (e: Exception) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
                throw IOException("WLAN-Adapter $host:$port nicht erreichbar (mit dem Adapter-WLAN verbunden?)", e)
            }
            socket.tcpNoDelay = true
            log.add("WLAN verbunden: $host:$port" + if (wifi == null) " (ohne WLAN-Bindung)" else "")
            return WifiLink(socket)
        }
    }
}

// ---------- Bluetooth LE (Vgate, Veepeak, OBDLink CX, …) ----------

@SuppressLint("MissingPermission")
class BleLink private constructor(private val log: DiagLog) : ElmLink {

    companion object {
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private fun u(short: String): UUID = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")

        /** Known (service, notify, write) combinations of ELM327 BLE adapters. */
        private val KNOWN = listOf(
            Triple(u("fff0"), u("fff1"), u("fff2")),
            Triple(u("ffe0"), u("ffe1"), u("ffe1")),
            Triple(u("18f0"), u("2af0"), u("2af1")),
        )

        fun open(ctx: Context, adapter: BluetoothAdapter, address: String, log: DiagLog): BleLink {
            val link = BleLink(log)
            link.connect(ctx, adapter.getRemoteDevice(address))
            return link
        }
    }

    private val buffer = java.util.ArrayDeque<Byte>()
    private val lock = Object()
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val connected = Semaphore(0)
    private val discovered = Semaphore(0)
    private val descriptorDone = Semaphore(0)
    private val writeDone = Semaphore(0)
    @Volatile
    private var closed = false

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected.release()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                closed = true
                connected.release()
                discovered.release()
                writeDone.release()
                synchronized(lock) { lock.notifyAll() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            discovered.release()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            descriptorDone.release()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeDone.release()
        }

        @Deprecated("below API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            received(c.value ?: return)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            received(value)
        }
    }

    private fun received(bytes: ByteArray) {
        synchronized(lock) {
            bytes.forEach { buffer.addLast(it) }
            lock.notifyAll()
        }
    }

    private fun connect(ctx: Context, device: BluetoothDevice) {
        val g = if (Build.VERSION.SDK_INT >= 23) device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
        else device.connectGatt(ctx, false, callback)
        gatt = g
        if (!connected.tryAcquire(8, TimeUnit.SECONDS) || closed) {
            close()
            throw IOException("BLE-Adapter nicht erreichbar (Zündung an?)")
        }
        log.add("BLE verbunden")
        // Many adapters miss the first service discovery right after connecting: wait, retry once.
        Thread.sleep(600)
        g.discoverServices()
        if (!discovered.tryAcquire(6, TimeUnit.SECONDS) && !closed) {
            log.add("BLE: Dienste beim ersten Versuch nicht gefunden – neuer Versuch")
            g.discoverServices()
            if (!discovered.tryAcquire(6, TimeUnit.SECONDS)) {
                close()
                throw IOException("BLE: Dienste nicht gefunden")
            }
        }
        if (closed) {
            close()
            throw IOException("BLE getrennt")
        }
        val (notify, write) = pickCharacteristics(g) ?: run {
            close()
            throw IOException("BLE: kein ELM327-Dienst gefunden")
        }
        log.add("BLE Dienst ${notify.service.uuid}, Empfang ${notify.uuid}, Senden ${write.uuid}")
        writeChar = write
        g.setCharacteristicNotification(notify, true)
        val desc = notify.getDescriptor(CCCD)
        if (desc != null) {
            val v = if (notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(desc, v)
            } else {
                @Suppress("DEPRECATION")
                desc.value = v
                @Suppress("DEPRECATION")
                g.writeDescriptor(desc)
            }
            descriptorDone.tryAcquire(3, TimeUnit.SECONDS)
        }
    }

    private fun pickCharacteristics(g: BluetoothGatt): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        for ((s, n, w) in KNOWN) {
            val svc = g.getService(s) ?: continue
            val nc = svc.getCharacteristic(n) ?: continue
            val wc = svc.getCharacteristic(w) ?: continue
            return nc to wc
        }
        // Generic: a service that can both notify and write
        val canNotify = BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE
        val canWrite = BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        for (svc in g.services) {
            if (svc.uuid.toString().startsWith("000018")) continue // standard services (GAP, GATT, battery …)
            val nc = svc.characteristics.firstOrNull { it.properties and canNotify != 0 } ?: continue
            val wc = svc.characteristics.firstOrNull { it.properties and canWrite != 0 } ?: continue
            return nc to wc
        }
        return null
    }

    private fun send(bytes: ByteArray) {
        val g = gatt ?: throw IOException("Nicht verbunden")
        val c = writeChar ?: throw IOException("Nicht verbunden")
        val type = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        var i = 0
        while (i < bytes.size) {
            if (closed) throw IOException("BLE getrennt")
            val chunk = bytes.copyOfRange(i, minOf(i + 20, bytes.size))
            writeDone.drainPermits()
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, chunk, type) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.writeType = type
                @Suppress("DEPRECATION")
                c.value = chunk
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
            if (!ok) throw IOException("BLE: Senden fehlgeschlagen")
            writeDone.tryAcquire(1, TimeUnit.SECONDS)
            i += 20
        }
    }

    override val inputStream: InputStream = object : InputStream() {
        override fun available(): Int = synchronized(lock) { buffer.size }

        override fun read(): Int = synchronized(lock) {
            while (buffer.isEmpty()) {
                if (closed) return -1
                lock.wait(200)
            }
            buffer.removeFirst().toInt() and 0xFF
        }
    }

    override val outputStream: OutputStream = object : OutputStream() {
        private val pending = java.io.ByteArrayOutputStream()
        override fun write(b: Int) = pending.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = pending.write(b, off, len)
        override fun flush() {
            val bytes = pending.toByteArray()
            pending.reset()
            if (bytes.isNotEmpty()) send(bytes)
        }
    }

    override fun close() {
        closed = true
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        synchronized(lock) { lock.notifyAll() }
    }
}

/** Searches BLE devices for a few seconds (needs BLUETOOTH_SCAN, below Android 12 location). */
@SuppressLint("MissingPermission")
class BleScan(private val adapter: BluetoothAdapter, private val onFound: (BluetoothDevice, String) -> Unit) {
    private val seen = HashSet<String>()
    private val cb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device
            if (!seen.add(d.address)) return
            val devName: String? = try {
                d.name
            } catch (_: SecurityException) {
                null
            }
            val name = result.scanRecord?.deviceName ?: devName ?: "(ohne Namen)"
            onFound(d, name)
        }
    }

    fun start(): Boolean = try {
        val s = adapter.bluetoothLeScanner ?: return false
        s.startScan(cb)
        true
    } catch (e: Exception) {
        false
    }

    fun stop() {
        try {
            adapter.bluetoothLeScanner?.stopScan(cb)
        } catch (_: Exception) {
        }
    }
}
