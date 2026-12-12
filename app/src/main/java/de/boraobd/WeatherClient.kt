package de.boraobd

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Coldest temperature of the next three days from Open-Meteo (free, no key).
 * Only a rounded position (about 10 km) is sent.
 */
object WeatherClient {
    fun minTempNext3Days(lat: Double, lng: Double): Double? {
        val url = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.1f&longitude=%.1f&daily=temperature_2m_min&forecast_days=3&timezone=auto",
            lat, lng,
        )
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val arr = json.getJSONObject("daily").getJSONArray("temperature_2m_min")
            return (0 until arr.length()).mapNotNull { i -> arr.optDouble(i, Double.NaN).takeIf { !it.isNaN() } }.minOrNull()
        } finally {
            conn.disconnect()
        }
    }

    /** Current air temperature at a rounded position, or null. */
    fun currentTemp(lat: Double, lng: Double): Double? {
        val url = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.1f&longitude=%.1f&current=temperature_2m&timezone=auto",
            lat, lng,
        )
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            return json.getJSONObject("current").optDouble("temperature_2m", Double.NaN).takeIf { !it.isNaN() }
        } finally {
            conn.disconnect()
        }
    }
}
