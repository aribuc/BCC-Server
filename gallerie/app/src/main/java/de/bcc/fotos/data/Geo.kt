package de.bcc.fotos.data

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Place of a photo; `city`/`region` empty if only the country is known. */
data class Place(val city: String, val region: String, val country: String) {
    /** e.g. "Berlin, Deutschland" or only "Frankreich". */
    val label: String get() = listOf(city, country).filter { it.isNotEmpty() }.joinToString(", ")
}

/**
 * Looking up places offline: GPS → nearest place (at most 50 km), otherwise only the country.
 * Same file as in the desktop app (assets/places.bin, GeoNames CC BY 4.0) – nothing goes to the internet.
 */
class Geo(private val b: ByteBuffer) {
    private val count = b.getInt(8)
    private val admins = b.getInt(12)
    private val stringsLen = b.getInt(20)
    private val cells = HEADER
    private val places = cells + (ROWS * COLS + 1) * 4
    private val admin1 = places + count * PLACE
    private val countries = admin1 + admins * 4
    private val rasterRows = countries + b.getInt(16) * 2
    private val rasterRuns = rasterRows + (R_ROWS + 1) * 4
    private val runs = b.getInt(24)
    private val strings = rasterRuns + runs * 4

    init {
        val magic = ByteArray(8).also { b.duplicate().get(it) }
        require(magic.contentEquals(MAGIC) && strings + stringsLen == b.capacity()) { "The place data is damaged" }
    }

    fun lookup(lat: Double, lon: Double): Place? {
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        nearest(lat, lon)?.let { return place(it) }
        return rasterCountry(lat, lon)?.let { Place("", "", countryName(it)) }
    }

    private fun nearest(lat: Double, lon: Double): Int? {
        val dlat = MAX_KM / KM_PER_DEGREE
        var best = -1
        var bestKm = Double.MAX_VALUE
        for (row in cellRow(lat - dlat)..cellRow(lat + dlat)) {
            val lo = row - 90.0
            val worst = minOf(maxOf(abs(lo), abs(lo + 1)), abs(lat) + dlat, 90.0)
            val c = cos(Math.toRadians(worst))
            val first: Long
            val n: Long
            if (c < 1e-3) {
                first = 0
                n = COLS.toLong()
            } else {
                val dlon = dlat / c
                first = floor(lon - dlon + 180).toLong()
                n = min(floor(lon + dlon + 180).toLong() - first + 1, COLS.toLong())
            }
            for (step in 0 until n) {
                val cell = row * COLS + Math.floorMod(first + step, COLS.toLong()).toInt()
                val start = b.getInt(cells + cell * 4)
                val end = min(b.getInt(cells + cell * 4 + 4), count)
                for (i in start until end) {
                    val r = places + i * PLACE
                    val plat = b.getFloat(r).toDouble()
                    if (abs(plat - lat) > dlat) continue
                    val km = haversineKm(lat, lon, plat, b.getFloat(r + 4).toDouble())
                    if (km <= MAX_KM && km < bestKm) {
                        best = i
                        bestKm = km
                    }
                }
            }
        }
        return best.takeIf { it >= 0 }
    }

    private fun place(i: Int): Place {
        val r = places + i * PLACE
        val admin = b.getShort(r + 16).toInt() and 0xffff
        val region = if (admin < admins) string(b.getInt(admin1 + admin * 4)) else ""
        val code = String(byteArrayOf(b.get(r + 18), b.get(r + 19)), Charsets.US_ASCII)
        return Place(string(b.getInt(r + 12)), region, countryName(code))
    }

    private fun string(offset: Int): String {
        if (offset !in 0 until stringsLen) return ""
        val len = b.get(strings + offset).toInt() and 0xff
        if (offset + 1 + len > stringsLen) return ""
        val bytes = ByteArray(len)
        b.duplicate().apply { position(strings + offset + 1) }.get(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun rasterCountry(lat: Double, lon: Double): String? {
        val row = floor((lat + 90) * R_RES).toInt().coerceIn(0, R_ROWS - 1)
        val col = floor((lon + 180) * R_RES).toInt().coerceIn(0, R_COLS - 1)
        val start = b.getInt(rasterRows + row * 4)
        val end = min(b.getInt(rasterRows + row * 4 + 4), runs)
        if (start >= end) return null
        fun runCol(run: Int) = b.getShort(rasterRuns + run * 4).toInt() and 0xffff
        var lo = start
        var hi = end
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (runCol(mid) <= col) lo = mid else hi = mid
        }
        val country = b.get(rasterRuns + lo * 4 + 2).toInt() and 0xff
        if (country == 0) return null
        val at = countries + country * 2
        if (at + 2 > rasterRows) return null
        return String(byteArrayOf(b.get(at), b.get(at + 1)), Charsets.US_ASCII)
    }

    companion object {
        private val MAGIC = byteArrayOf('M'.code.toByte(), 'S'.code.toByte(), 'G'.code.toByte(), 'E'.code.toByte(), 'O'.code.toByte(), 0, 1, 0)
        private const val HEADER = 32
        private const val ROWS = 180
        private const val COLS = 360
        private const val PLACE = 20
        private const val R_RES = 10.0
        private const val R_ROWS = 1800
        private const val R_COLS = 3600
        private const val MAX_KM = 50.0
        private const val EARTH_KM = 6371.0088
        private const val KM_PER_DEGREE = EARTH_KM * Math.PI / 180.0

        fun load(context: Context): Geo = context.assets.open("places.bin").use { fromBytes(it.readBytes()) }

        fun fromBytes(bytes: ByteArray) = Geo(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))

        private fun cellRow(lat: Double) = floor(lat + 90).toInt().coerceIn(0, ROWS - 1)

        @Suppress("DEPRECATION")
        private fun countryName(code: String): String = Locale("", code).getDisplayCountry(Locale.ENGLISH).ifEmpty { code }

        private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val p1 = Math.toRadians(lat1)
            val p2 = Math.toRadians(lat2)
            val dp = p2 - p1
            val dl = Math.toRadians(lon2 - lon1)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * EARTH_KM * asin(min(sqrt(a), 1.0))
        }
    }
}
