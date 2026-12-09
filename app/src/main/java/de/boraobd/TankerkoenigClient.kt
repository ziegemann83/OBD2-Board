package de.boraobd

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Fetches current E5 prices of the stations nearby from Tankerkönig
 * (data of the Markttransparenzstelle für Kraftstoffe, free API key needed).
 */
object TankerkoenigClient {
    fun fetchE5Average(apiKey: String, lat: Double, lng: Double, radiusKm: Int = 10): Double {
        val url = String.format(
            Locale.US,
            "https://creativecommons.tankerkoenig.de/json/list.php?lat=%.4f&lng=%.4f&rad=%d&sort=dist&type=e5&apikey=%s",
            lat, lng, radiusKm, apiKey.trim(),
        )
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            if (!json.optBoolean("ok", false)) {
                throw IllegalStateException(json.optString("message", "Tankerkönig-Fehler"))
            }
            val stations = json.getJSONArray("stations")
            val prices = ArrayList<Double>()
            for (i in 0 until stations.length()) {
                val st = stations.getJSONObject(i)
                if (st.optBoolean("isOpen", true)) prices.add(st.optDouble("price", Double.NaN))
            }
            return PriceHistory.stationAverage(prices)
                ?: throw IllegalStateException("Keine geöffnete Tankstelle im Umkreis")
        } finally {
            conn.disconnect()
        }
    }
}
