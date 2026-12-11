package de.boraobd

import android.content.SharedPreferences
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Sends messages and files to the user's own Telegram bot. Everything goes into an outbox
 * folder first and is sent when the screen has internet; in the car it often has none.
 * The bot token is never written to the diagnostic log.
 */
class Telegram(private val prefs: SharedPreferences, filesDir: File, private val log: DiagLog) {
    private val outbox = File(filesDir, "telegram_out").apply { mkdirs() }
    private val lock = Any()
    @Volatile private var flushing = false

    var token: String
        get() = prefs.getString("tgToken", "") ?: ""
        set(v) = prefs.edit().putString("tgToken", v.trim()).apply()
    var chatId: String
        get() = prefs.getString("tgChat", "") ?: ""
        set(v) = prefs.edit().putString("tgChat", v.trim()).apply()
    var enabled: Boolean
        get() = prefs.getBoolean("tgOn", false)
        set(v) = prefs.edit().putBoolean("tgOn", v).apply()
    var sendTrips: Boolean
        get() = prefs.getBoolean("tgTrips", true)
        set(v) = prefs.edit().putBoolean("tgTrips", v).apply()
    var sendWarnings: Boolean
        get() = prefs.getBoolean("tgWarn", true)
        set(v) = prefs.edit().putBoolean("tgWarn", v).apply()
    var sendDiag: Boolean
        get() = prefs.getBoolean("tgDiag", false)
        set(v) = prefs.edit().putBoolean("tgDiag", v).apply()

    val ready get() = enabled && token.isNotBlank() && chatId.isNotBlank()

    fun pending(): Int = outbox.listFiles { f -> f.name.endsWith(".msg") || f.name.endsWith(".doc") }?.size ?: 0

    /** Queues a text message and tries to send right away. */
    fun send(text: String) {
        if (!ready) return
        synchronized(lock) {
            File(outbox, "${stamp()}.msg").writeText(text.take(4000))
            trim()
        }
        flush()
    }

    /** Queues a file (e.g. the diagnostic log) with a caption. */
    fun sendFile(fileName: String, caption: String, write: (java.io.OutputStream) -> Unit) {
        if (!ready) return
        synchronized(lock) {
            val s = stamp()
            File(outbox, "$s.doc").outputStream().use(write)
            File(outbox, "$s.meta").writeText(fileName + "\n" + caption.take(1000))
            trim()
        }
        flush()
    }

    private var lastStamp = 0L
    private fun stamp(): String {
        val now = maxOf(System.currentTimeMillis(), lastStamp + 1)
        lastStamp = now
        return now.toString()
    }

    /** Keeps the outbox below 20 MB and 200 entries, dropping the oldest. */
    private fun trim() {
        val files = outbox.listFiles()?.sortedBy { it.name } ?: return
        var bytes = files.sumOf { it.length() }
        var entries = files.count { !it.name.endsWith(".meta") }
        for (f in files) {
            if (bytes <= 20_000_000 && entries <= 200) break
            if (f.name.endsWith(".meta")) continue
            bytes -= f.length()
            entries--
            f.delete()
            File(outbox, f.nameWithoutExtension + ".meta").delete()
        }
    }

    /** Sends whatever is waiting, oldest first; stops at the first network error. */
    fun flush() {
        if (!ready || flushing) return
        flushing = true
        Thread {
            try {
                val items = synchronized(lock) {
                    outbox.listFiles { f -> f.name.endsWith(".msg") || f.name.endsWith(".doc") }?.sortedBy { it.name }
                } ?: emptyList()
                for (f in items) {
                    try {
                        if (f.name.endsWith(".msg")) {
                            postText(f.readText())
                        } else {
                            val meta = File(outbox, f.nameWithoutExtension + ".meta")
                            val lines = if (meta.exists()) meta.readText() else "datei.txt\n"
                            postFile(f, lines.substringBefore('\n'), lines.substringAfter('\n', ""))
                            meta.delete()
                        }
                        f.delete()
                    } catch (e: TelegramRejected) {
                        // Telegram refused this one (bad token, chat, too big): drop it, it would never go through
                        log.add("Telegram lehnt ab: ${e.message}")
                        f.delete()
                        File(outbox, f.nameWithoutExtension + ".meta").delete()
                        if (e.code == 401 || e.code == 404) break
                    }
                }
            } catch (e: IOException) {
                // Offline: try again later
            } finally {
                flushing = false
            }
        }.start()
    }

    class TelegramRejected(val code: Int, msg: String) : IOException(msg)

    private fun api(method: String) = URL("https://api.telegram.org/bot${token}/$method")

    private fun check(c: HttpURLConnection) {
        val code = c.responseCode
        if (code == 200) {
            c.inputStream.use { it.readBytes() }
            return
        }
        val body = try {
            c.errorStream?.use { String(it.readBytes()) } ?: ""
        } catch (e: IOException) {
            ""
        }
        val desc = try {
            JSONObject(body).optString("description", "HTTP $code")
        } catch (e: Exception) {
            "HTTP $code"
        }
        if (code in 400..499) throw TelegramRejected(code, desc)
        throw IOException(desc)
    }

    private fun postText(text: String) {
        val c = api("sendMessage").openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 15000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
        val body = "chat_id=" + URLEncoder.encode(chatId, "UTF-8") + "&text=" + URLEncoder.encode(text, "UTF-8")
        c.outputStream.use { it.write(body.toByteArray()) }
        try {
            check(c)
        } finally {
            c.disconnect()
        }
    }

    private fun postFile(file: File, name: String, caption: String) {
        val boundary = "obd2board" + System.nanoTime()
        val c = api("sendDocument").openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 60000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setChunkedStreamingMode(64 * 1024)
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        c.outputStream.use { out ->
            fun field(k: String, v: String) {
                out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n".toByteArray())
                out.write(v.toByteArray())
                out.write("\r\n".toByteArray())
            }
            field("chat_id", chatId)
            if (caption.isNotBlank()) field("caption", caption)
            val safe = name.replace("\"", "")
            out.write(
                ("--$boundary\r\nContent-Disposition: form-data; name=\"document\"; filename=\"$safe\"\r\n" +
                    "Content-Type: application/octet-stream\r\n\r\n").toByteArray(),
            )
            file.inputStream().use { it.copyTo(out) }
            out.write("\r\n--$boundary--\r\n".toByteArray())
        }
        try {
            check(c)
        } finally {
            c.disconnect()
        }
    }

    /**
     * Finds the chat: the user writes anything to the bot first, then this reads the last
     * update. Blocking, call from a background thread. Returns the chat's name or throws.
     */
    fun detectChat(): String {
        val c = api("getUpdates").openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 15000
        val text = try {
            if (c.responseCode != 200) {
                throw IOException(if (c.responseCode == 401 || c.responseCode == 404) "Bot-Token ungültig" else "HTTP ${c.responseCode}")
            }
            c.inputStream.use { String(it.readBytes()) }
        } finally {
            c.disconnect()
        }
        val result = JSONObject(text).optJSONArray("result") ?: throw IOException("keine Antwort")
        for (i in result.length() - 1 downTo 0) {
            val msg = result.getJSONObject(i).optJSONObject("message") ?: continue
            val chat = msg.optJSONObject("chat") ?: continue
            chatId = chat.optLong("id").toString()
            return chat.optString("first_name").ifBlank { chat.optString("title", "Chat") }
        }
        throw IOException("Noch keine Nachricht an den Bot – erst in Telegram /start an den Bot schicken")
    }

    /** The bot's @username (for the t.me link), or null. */
    fun botUsername(): String? = try {
        val c = api("getMe").openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 10000
        try {
            if (c.responseCode != 200) null
            else JSONObject(c.inputStream.use { String(it.readBytes()) }).optJSONObject("result")?.optString("username")?.ifBlank { null }
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        null
    }
}
