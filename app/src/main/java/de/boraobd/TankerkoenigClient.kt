package de.boraobd

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** One petrol station with its current E5 price. */
data class Station(
    val name: String,
    val brand: String,
    val address: String,
    val distKm: Double,
    val price: Double?,
    val isOpen: Boolean,
    val lat: Double,
    val lng: Double,
)

object Stations {
    /** Open stations with a price, cheapest first; equal prices sorted by distance. */
    fun cheapest(list: List<Station>): List<Station> =
        list.filter { it.isOpen && it.price != null && it.price > 0.5 }
            .sortedWith(compareBy<Station>({ it.price }, { it.distKm }))

    /** Price alarm: at most once per day, only when a station is at or below the threshold. */
    fun shouldAlert(cheapest: Station?, threshold: Double, lastAlertDay: Long, today: Long): Boolean =
        threshold > 0 && cheapest?.price != null && cheapest.price <= threshold && lastAlertDay != today
}

/**
 * Current E5 prices of the stations nearby from Tankerkönig
 * (data of the Markttransparenzstelle für Kraftstoffe, free API key needed).
 */
object TankerkoenigClient {
    fun fetchStations(apiKey: String, lat: Double, lng: Double, radiusKm: Int = 10): List<Station> {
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
            val arr = json.getJSONArray("stations")
            return (0 until arr.length()).map { i ->
                val st = arr.getJSONObject(i)
                val street = (st.optString("street", "") + " " + st.optString("houseNumber", "")).trim()
                Station(
                    name = st.optString("name", "Tankstelle"),
                    brand = st.optString("brand", ""),
                    address = listOf(street, st.optString("place", "")).filter { it.isNotBlank() }.joinToString(", "),
                    distKm = st.optDouble("dist", 0.0),
                    price = st.optDouble("price", Double.NaN).takeIf { !it.isNaN() },
                    isOpen = st.optBoolean("isOpen", true),
                    lat = st.optDouble("lat", 0.0),
                    lng = st.optDouble("lng", 0.0),
                )
            }
        } finally {
            conn.disconnect()
        }
    }
}
