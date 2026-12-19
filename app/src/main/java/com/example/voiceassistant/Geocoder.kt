package com.example.voiceassistant

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 免费地理编码：Photon（基于 OpenStreetMap，无需 API Key）
 * https://photon.komoot.io/api/?q=天安门&limit=1
 */
object Geocoder {
    data class Result(val lat: Double, val lon: Double, val name: String)

    fun search(q: String): Result? {
        // Photon 不支持 lang=zh（会 400），中文直接查即可返回中文名称
        val urlStr = "https://photon.komoot.io/api/?q=" + URLEncoder.encode(q, "UTF-8") + "&limit=1"
        repeat(2) { attempt ->
            var conn: HttpURLConnection? = null
            try {
                val url = URL(urlStr)
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "VoiceAssistant/1.0 (Android)")
                }
                val code = conn.responseCode
                if (code != 200) {
                    android.util.Log.w("VoiceAssistant", "Geocoder HTTP $code for $q (try ${attempt + 1})")
                    return@repeat
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val features = JSONObject(body).optJSONArray("features") ?: return null
                if (features.length() == 0) return null
                val f = features.getJSONObject(0)
                val coords = f.getJSONObject("geometry").getJSONArray("coordinates")
                val lon = coords.getDouble(0)
                val lat = coords.getDouble(1)
                val name = f.optJSONObject("properties")?.optString("name").orEmpty().ifEmpty { q }
                android.util.Log.i("VoiceAssistant", "Geocoder ok: $q -> $name ($lat,$lon)")
                return Result(lat, lon, name)
            } catch (e: Exception) {
                android.util.Log.w("VoiceAssistant", "Geocoder error (try ${attempt + 1}): $e")
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    /** WGS84 -> GCJ-02（高德坐标） */
    fun wgs84ToGcj02(lat: Double, lon: Double): DoubleArray {
        if (outOfChina(lat, lon)) return doubleArrayOf(lat, lon)
        var dLat = transformLat(lon - 105.0, lat - 35.0)
        var dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * PI)
        dLon = (dLon * 180.0) / (A / sqrtMagic * cos(radLat) * PI)
        return doubleArrayOf(lat + dLat, lon + dLon)
    }

    private const val A = 6378245.0
    private const val EE = 0.00669342162296594323

    private fun outOfChina(lat: Double, lon: Double): Boolean {
        return lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271
    }

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLon(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(kotlin.math.abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }
}
