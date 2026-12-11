package de.boraobd

import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * A tiny web page on the OttoScreen, opened on the phone via QR code, to paste the
 * Telegram bot token and the Tankerkönig key there instead of typing on the car screen.
 * Only reachable in the same WLAN / hotspot, with a random code in the address, for 10 minutes.
 */
class SetupServer(
    /** Called on a worker thread with the pasted values; returns the HTML message for the phone. */
    private val onSubmit: (telegramToken: String?, apiKey: String?) -> String,
) {
    private val code = buildString {
        val r = SecureRandom()
        val abc = "abcdefghjkmnpqrstuvwxyz23456789"
        repeat(10) { append(abc[r.nextInt(abc.length)]) }
    }
    private var server: ServerSocket? = null
    @Volatile private var running = false

    /** Starts the server; returns the address for the QR code or null if there is no network. */
    fun start(): String? {
        val ip = localIp() ?: return null
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(PORT))
        s.soTimeout = 1000
        server = s
        running = true
        val until = System.currentTimeMillis() + 10 * 60_000
        Thread {
            while (running && System.currentTimeMillis() < until) {
                val c = try { s.accept() } catch (e: Exception) { null } ?: continue
                try { handle(c) } catch (_: Exception) { } finally { try { c.close() } catch (_: Exception) { } }
            }
            stop()
        }.start()
        return "http://$ip:$PORT/$code"
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) { }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 10000
        val inp = c.getInputStream().buffered()
        fun line(): String {
            val b = StringBuilder()
            while (true) {
                val ch = inp.read()
                if (ch < 0 || ch == '\n'.code) break
                if (ch != '\r'.code) b.append(ch.toChar())
                if (b.length > 8192) break
            }
            return b.toString()
        }
        val req = line().split(' ')
        var length = 0
        while (true) {
            val h = line()
            if (h.isEmpty()) break
            if (h.lowercase().startsWith("content-length:")) length = h.substringAfter(':').trim().toIntOrNull() ?: 0
        }
        val method = req.getOrNull(0) ?: ""
        val path = req.getOrNull(1) ?: ""
        val body = when {
            path != "/$code" -> null
            method == "POST" -> {
                val raw = ByteArray(length.coerceIn(0, 65536))
                var n = 0
                while (n < raw.size) { val r = inp.read(raw, n, raw.size - n); if (r < 0) break; n += r }
                val form = String(raw, 0, n).split('&').associate {
                    URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
                }
                page(onSubmit(
                    form["tg"]?.let { BotTokenFile.extract(it) },
                    form["key"]?.let { ApiKeyFile.extract(it) },
                ))
            }
            else -> page(null)
        }
        val bytes = (body ?: "<h3>Nicht gefunden – bitte den QR-Code neu scannen.</h3>").toByteArray()
        val head = "HTTP/1.1 ${if (body == null) "404 Not Found" else "200 OK"}\r\n" +
            "Content-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        c.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
    }

    private fun page(message: String?) = """<!DOCTYPE html><html lang="de"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>OBD2 Board einrichten</title>
<style>body{font-family:sans-serif;background:#0b0c10;color:#f3f4f7;margin:0;padding:20px;max-width:520px}
input{width:100%;box-sizing:border-box;padding:12px;margin:6px 0 16px;border-radius:8px;border:1px solid #23262f;background:#16181f;color:#f3f4f7;font-size:16px}
button{width:100%;padding:14px;border:0;border-radius:8px;background:#34d399;color:#0b0c10;font-size:17px;font-weight:bold}
.msg{background:#16181f;border-left:4px solid #34d399;padding:12px;margin-bottom:18px;line-height:1.5}
a{color:#34d399}small{color:#8b93a3}</style></head><body>
<h2>OBD2 Board einrichten</h2>
${if (message != null) "<div class=\"msg\">$message</div>" else ""}
<form method="post">
<label>Telegram-Bot-Token<br><small>von @BotFather, Form 123456789:AA…</small></label>
<input name="tg" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="leer lassen = nicht ändern">
<label>Tankerkönig-API-Schlüssel<br><small>Form xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx</small></label>
<input name="key" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="leer lassen = nicht ändern">
<button type="submit">An die OttoScreen schicken</button></form>
<p><small>Die Daten gehen nur direkt an die OttoScreen im selben WLAN. Diese Seite funktioniert 10 Minuten.</small></p>
</body></html>"""

    companion object {
        const val PORT = 8765

        /** The WLAN / hotspot IPv4 address of this device. */
        fun localIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }?.hostAddress
        } catch (e: Exception) {
            null
        }
    }
}
