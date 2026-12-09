package de.boraobd

import android.content.SharedPreferences
import org.json.JSONObject

/** Backup of settings and logbook as one JSON text file (saved via the Android file picker). */
object Backup {
    private const val MAGIC = "obd2-board-backup"

    fun export(prefs: SharedPreferences, tripsCsv: String): String {
        val p = JSONObject()
        for ((k, v) in prefs.all) {
            val e = JSONObject()
            when (v) {
                is Boolean -> e.put("t", "b").put("v", v)
                is Int -> e.put("t", "i").put("v", v)
                is Long -> e.put("t", "l").put("v", v)
                is Float -> e.put("t", "f").put("v", v.toDouble())
                is String -> e.put("t", "s").put("v", v)
                else -> continue // string sets are not used
            }
            p.put(k, e)
        }
        return JSONObject()
            .put("format", MAGIC)
            .put("version", 1)
            .put("created", System.currentTimeMillis())
            .put("prefs", p)
            .put("trips", tripsCsv)
            .toString(1)
    }

    /** Throws IllegalArgumentException for files that are not a backup of this app. */
    fun import(text: String, prefs: SharedPreferences, store: TripStore) {
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IllegalArgumentException("Keine gültige Sicherungsdatei")
        }
        if (json.optString("format") != MAGIC) throw IllegalArgumentException("Keine Sicherung von OBD2 Board")
        val p = json.getJSONObject("prefs")
        val ed = prefs.edit().clear()
        for (k in p.keys()) {
            val e = p.getJSONObject(k)
            when (e.optString("t")) {
                "b" -> ed.putBoolean(k, e.getBoolean("v"))
                "i" -> ed.putInt(k, e.getInt("v"))
                "l" -> ed.putLong(k, e.getLong("v"))
                "f" -> ed.putFloat(k, e.getDouble("v").toFloat())
                "s" -> ed.putString(k, e.getString("v"))
            }
        }
        ed.commit()
        store.replaceAll(json.optString("trips", ""))
    }
}
