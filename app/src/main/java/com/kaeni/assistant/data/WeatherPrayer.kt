package com.kaeni.assistant.data

import android.content.Context
import android.content.SharedPreferences
import com.kaeni.assistant.util.ArabicText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Real weather + prayer times, free and keyless:
 *  - Weather: Open-Meteo (https://api.open-meteo.com), no API key.
 *  - Prayer times: Aladhan (https://api.aladhan.com), method 5 =
 *    Egyptian General Authority of Survey, no API key.
 *
 * Everything returned is ready to speak in Egyptian Arabic. Results
 * are cached in SharedPreferences under keys that carry the
 * coordinates and the date, so a network failure falls back to the
 * last cached answer with an honest "this is old, from <date>" note
 * instead of inventing numbers. With no cache at all it says so.
 *
 * Call [init] once (e.g. from KaeniApp). Without it the functions
 * still work, just with no cache to fall back on.
 */
object WeatherPrayer {

    /** Default location: Giza. */
    const val DEFAULT_LAT = 30.0131
    const val DEFAULT_LON = 31.2089
    const val DEFAULT_CITY = "الجيزة"

    private const val PREFS_NAME = "kaeni_weather_prayer"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val MAX_HTTP_BODY_CHARS = 256 * 1024
    private const val READ_TIMEOUT_MS = 10_000

    // Weather younger than this is served straight from cache: the
    // temperature does not change minute to minute, and the free
    // APIs stay un-hammered. Prayer times never change within a
    // day, so today's cached schedule is always used as-is.
    private const val WEATHER_FRESH_MS = 30 * 60_000L

    // Cache entries older than this are pruned on write.
    private const val CACHE_MAX_AGE_MS = 7L * 24 * 60 * 60_000L

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            synchronized(this) {
                if (prefs == null) {
                    prefs = context.applicationContext
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                }
            }
        }
    }

    private fun validCoordinates(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lat in -90.0..90.0 &&
            lon.isFinite() && lon in -180.0..180.0

    // ----------------------------------------------------------------
    // Public spoken answers
    // ----------------------------------------------------------------

    /**
     * Spoken weather for [cityName]: current temperature, feels-like,
     * sky description, today's high/low and rain probability.
     * On network failure returns the last cached reading for these
     * coordinates, clearly marked as old with its date; with no
     * cache it says plainly that it cannot reach the weather.
     */
    suspend fun spokenWeather(
        lat: Double = DEFAULT_LAT,
        lon: Double = DEFAULT_LON,
        cityName: String = DEFAULT_CITY
    ): String {
        if (!validCoordinates(lat, lon)) {
            return "الموقع المحفوظ عندي مش صحيح، راجع خط العرض والطول في الإعدادات."
        }
        val now = System.currentTimeMillis()
        val cached = latestCachedWeather(lat, lon)
        // Fresh means: fetched minutes ago AND on today's date AND
        // not future-dated. Yesterday 23:50 data asked about at
        // 00:10 must not present yesterday's high/low as today's.
        val cacheAgeMs = cached?.let { now - it.fetchedAtMs }
        if (cached != null && cacheAgeMs != null &&
            cacheAgeMs in 0 until WEATHER_FRESH_MS &&
            dateKey(cached.fetchedAtMs) == dateKey(now)
        ) {
            return describeWeather(cached, cityName)
        }
        val fresh = fetchWeather(lat, lon)
        if (fresh != null) {
            cacheWeather(lat, lon, fresh)
            return describeWeather(fresh, cityName)
        }
        if (cached != null && cacheAgeMs != null &&
            cacheAgeMs <= CACHE_MAX_AGE_MS
        ) {
            return "النت مش شغال دلوقتي، فدي آخر بيانات طقس عندي " +
                "من ${staleWhen(cached.fetchedAtMs)} وممكن تكون اتغيرت. " +
                describeWeather(cached, cityName)
        }
        return "مش قادر أوصل لبيانات الطقس دلوقتي، النت مش شغال " +
            "ومفيش بيانات محفوظة عندي من قبل."
    }

    /**
     * Today's prayer times spoken in 12-hour Arabic:
     * الفجر / الشروق / الظهر / العصر / المغرب / العشا.
     * Falls back to the last cached schedule (marked old) offline.
     */
    suspend fun spokenPrayerTimes(
        lat: Double = DEFAULT_LAT,
        lon: Double = DEFAULT_LON
    ): String {
        if (!validCoordinates(lat, lon)) {
            return "الموقع المحفوظ عندي مش صحيح، راجع خط العرض والطول في الإعدادات."
        }
        val (day, staleNote) = prayerDay(lat, lon)
            ?: return "مش قادر أوصل لمواقيت الصلاة دلوقتي، النت مش شغال " +
                "ومفيش مواقيت محفوظة عندي من قبل."
        val parts = PRAYERS.map { prayer ->
            val minutes = day.minutes[prayer.key]
            if (minutes == null) null
            else "${prayer.arabicName} الساعة ${clock12(minutes)}${periodSuffix(prayer)}"
        }.filterNotNull()
        if (parts.isEmpty()) {
            return "مواقيت الصلاة اللي وصلتني ناقصة، جرّب تاني كمان شوية."
        }
        // A previous day's schedule is never called "today", even
        // with the stale note in front of it.
        val dayLabel = if (day.dateKey == dateKey(System.currentTimeMillis())) {
            "النهاردة"
        } else {
            "يوم ${day.dateKey}"
        }
        return staleNote + "مواقيت الصلاة $dayLabel: " +
            parts.joinToString("، ") + "."
    }

    /**
     * The next prayer and how long is left until it. Sunrise is not
     * a prayer, so it is skipped here. After Isha the next prayer is
     * tomorrow's Fajr, approximated from today's schedule (Fajr
     * moves by about a minute a day) and announced as approximate.
     */
    suspend fun spokenNextPrayer(
        lat: Double = DEFAULT_LAT,
        lon: Double = DEFAULT_LON
    ): String {
        if (!validCoordinates(lat, lon)) {
            return "الموقع المحفوظ عندي مش صحيح، راجع خط العرض والطول في الإعدادات."
        }
        val (day, staleNote) = prayerDay(lat, lon)
            ?: return "مش قادر أوصل لمواقيت الصلاة دلوقتي، النت مش شغال " +
                "ومفيش مواقيت محفوظة عندي من قبل."
        val nowMs = System.currentTimeMillis()

        // Candidates: today's five prayers, then tomorrow's Fajr
        // approximated from today's Fajr time. Each wall-clock time
        // is built with Calendar on its local date (not
        // midnight + minutes, and not +24h), so DST transition days
        // keep the correct local prayer time.
        data class Candidate(
            val prayer: Prayer,
            val atMs: Long,
            val minutesOfDay: Int,
            val tomorrowApprox: Boolean
        )

        val candidates = mutableListOf<Candidate>()
        for (prayer in PRAYERS) {
            if (prayer.key == "Sunrise") continue
            val minutes = day.minutes[prayer.key] ?: continue
            candidates += Candidate(
                prayer, wallClockMs(nowMs, minutes, addDays = 0), minutes, false
            )
        }
        day.minutes["Fajr"]?.let { fajr ->
            candidates += Candidate(
                PRAYERS.first { it.key == "Fajr" },
                wallClockMs(nowMs, fajr, addDays = 1),
                fajr,
                tomorrowApprox = true
            )
        }
        if (candidates.isEmpty()) {
            return "مواقيت الصلاة اللي وصلتني ناقصة، جرّب تاني كمان شوية."
        }

        // Chronological order, whatever order the cache held.
        // A prayer whose minute has just started counts as "now",
        // not as already missed; a long-past prayer is never
        // reported as "now" (no last-candidate fallback).
        val next = candidates
            .sortedBy { it.atMs }
            .firstOrNull { it.atMs >= nowMs - 59_999L }
            ?: return staleNote +
                "مواقيت الصلاة اللي عندي ناقصة ومش قادر أحدد الصلاة الجاية، " +
                "جرّب تاني كمان شوية."
        val remainingSec = ((next.atMs - nowMs) / 1000L).toInt()
        val clock = clock12(next.minutesOfDay)
        val period = periodSuffix(next.prayer)

        if (remainingSec <= 0) {
            return staleNote + "وقت صلاة ${next.prayer.arabicName} دلوقتي، " +
                "الساعة $clock$period."
        }
        val left = if (remainingSec < 60) {
            "أقل من دقيقة"
        } else {
            ArabicText.spokenDuration(remainingSec)
        }
        return if (next.tomorrowApprox) {
            staleNote + "الصلاة الجاية الفجر بكرة حوالي الساعة $clock$period، " +
                "فاضل عليها $left. وده توقيت تقريبي من آخر جدول عندي، " +
                "ممكن يفرق دقيقة."
        } else {
            staleNote + "الصلاة الجاية ${next.prayer.arabicName} " +
                "الساعة $clock$period، فاضل عليها $left."
        }
    }

    // ----------------------------------------------------------------
    // Prayer schedule: cache-first for today, network, stale fallback
    // ----------------------------------------------------------------

    private data class Prayer(
        val key: String,
        val arabicName: String,
        val period: String
    )

    private val PRAYERS = listOf(
        Prayer("Fajr", "الفجر", " الصبح"),
        Prayer("Sunrise", "الشروق", " الصبح"),
        Prayer("Dhuhr", "الظهر", " الضهر"),
        Prayer("Asr", "العصر", " العصر"),
        // "المغرب الساعة 5:12 المغرب" stutters; the name is enough.
        Prayer("Maghrib", "المغرب", ""),
        Prayer("Isha", "العشا", " بالليل")
    )

    private fun periodSuffix(prayer: Prayer): String = prayer.period

    /** One day's timings as minutes since local midnight. */
    private data class PrayerDay(
        val dateKey: String,
        val minutes: Map<String, Int>,
        val fetchedAtMs: Long
    )

    /**
     * Today's schedule plus a stale-warning prefix (empty when the
     * data is today's). Null only when offline with no cache at all.
     */
    private suspend fun prayerDay(lat: Double, lon: Double): Pair<PrayerDay, String>? {
        val todayKey = dateKey(System.currentTimeMillis())
        cachedPrayerDay(lat, lon, todayKey)?.let { return it to "" }

        val fresh = fetchPrayerDay(lat, lon, todayKey)
        if (fresh != null) {
            cachePrayerDay(lat, lon, fresh)
            return fresh to ""
        }
        val stale = latestCachedPrayerDay(lat, lon)
            ?.takeIf {
                System.currentTimeMillis() - it.fetchedAtMs <= CACHE_MAX_AGE_MS
            } ?: return null
        val note = "النت مش شغال دلوقتي، فدي مواقيت محفوظة عندي " +
            "من ${staleWhen(stale.fetchedAtMs)} وممكن تفرق دقايق عن النهاردة. "
        return stale to note
    }

    private suspend fun fetchPrayerDay(
        lat: Double,
        lon: Double,
        todayKey: String
    ): PrayerDay? {
        // Aladhan wants DD-MM-YYYY in the path; method 5 is the
        // Egyptian General Authority of Survey. Derived from
        // todayKey (not a fresh Date()) so crossing midnight
        // mid-fetch cannot cache tomorrow's times under today.
        val parts = todayKey.split("-")
        val apiDate = if (parts.size == 3) {
            "${parts[2]}-${parts[1]}-${parts[0]}"
        } else {
            SimpleDateFormat("dd-MM-yyyy", Locale.US).format(Date())
        }
        val url = "https://api.aladhan.com/v1/timings/$apiDate" +
            "?latitude=${coord(lat)}&longitude=${coord(lon)}&method=5"
        val root = httpGetJson(url) ?: return null
        val timings = root.optJSONObject("data")?.optJSONObject("timings")
            ?: return null
        val minutes = mutableMapOf<String, Int>()
        for (prayer in PRAYERS) {
            parseClockMinutes(timings.optString(prayer.key))?.let {
                minutes[prayer.key] = it
            }
        }
        // Fajr and Isha are the anchors for "next prayer"; a reply
        // missing either is not usable as a schedule.
        if (!minutes.containsKey("Fajr") || !minutes.containsKey("Isha")) {
            return null
        }
        return PrayerDay(todayKey, minutes, System.currentTimeMillis())
    }

    /** "05:12" or "05:12 (EET)" -> minutes since midnight. */
    private fun parseClockMinutes(raw: String): Int? {
        val match = Regex("""(\d{1,2}):(\d{2})""").find(raw) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 60 + minute
    }

    // ----------------------------------------------------------------
    // Weather fetch + description
    // ----------------------------------------------------------------

    private data class WeatherData(
        val tempC: Double,
        val feelsLikeC: Double,
        val humidityPct: Int?,
        val windKmh: Double?,
        val weatherCode: Int,
        val highC: Double?,
        val lowC: Double?,
        val rainChancePct: Int?,
        val fetchedAtMs: Long
    )

    private suspend fun fetchWeather(lat: Double, lon: Double): WeatherData? {
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=${coord(lat)}&longitude=${coord(lon)}" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature," +
            "weather_code,wind_speed_10m" +
            "&daily=temperature_2m_max,temperature_2m_min," +
            "precipitation_probability_max" +
            "&timezone=auto"
        val root = httpGetJson(url) ?: return null
        val current = root.optJSONObject("current") ?: return null
        if (!current.has("temperature_2m") || current.isNull("temperature_2m")) {
            return null
        }
        // Every numeric field is finiteness/range-checked: a
        // malformed reply ("temperature_2m": "hot") must degrade to
        // cache/no-data, never NaN into roundToInt() or the cache.
        val tempC = current.optDouble("temperature_2m")
            .takeIf { it.isFinite() && it in -90.0..60.0 } ?: return null
        val daily = root.optJSONObject("daily")
        fun dailyFirst(field: String): Double? {
            val array = daily?.optJSONArray(field) ?: return null
            if (array.length() == 0 || array.isNull(0)) return null
            return array.optDouble(0).takeIf { it.isFinite() }
        }
        fun optionalDouble(field: String): Double? =
            if (current.has(field) && !current.isNull(field)) {
                current.optDouble(field).takeIf { it.isFinite() }
            } else {
                null
            }
        return WeatherData(
            tempC = tempC,
            feelsLikeC = optionalDouble("apparent_temperature")
                ?.takeIf { it in -90.0..60.0 } ?: tempC,
            humidityPct = optionalDouble("relative_humidity_2m")
                ?.takeIf { it in 0.0..100.0 }?.roundToInt(),
            windKmh = optionalDouble("wind_speed_10m")
                ?.takeIf { it in 0.0..500.0 },
            weatherCode = current.optInt("weather_code", -1),
            highC = dailyFirst("temperature_2m_max")
                ?.takeIf { it in -90.0..60.0 },
            lowC = dailyFirst("temperature_2m_min")
                ?.takeIf { it in -90.0..60.0 },
            rainChancePct = dailyFirst("precipitation_probability_max")
                ?.takeIf { it in 0.0..100.0 }?.roundToInt(),
            fetchedAtMs = System.currentTimeMillis()
        )
    }

    private fun describeWeather(data: WeatherData, cityName: String): String {
        if (!data.tempC.isFinite() || !data.feelsLikeC.isFinite()) {
            return "بيانات الطقس اللي عندي مش سليمة، جرّب تاني كمان شوية."
        }
        val city = cityName.trim().ifBlank { DEFAULT_CITY }
        val sb = StringBuilder()
        sb.append("الطقس في $city دلوقتي: الحرارة ${data.tempC.roundToInt()} درجة")
        if (data.feelsLikeC.roundToInt() != data.tempC.roundToInt()) {
            sb.append("، والإحساس بيها ${data.feelsLikeC.roundToInt()} درجة")
        }
        sb.append("، والجو ${weatherDescription(data.weatherCode)}")
        data.humidityPct?.let { sb.append("، والرطوبة $it%") }
        data.windKmh?.takeIf { it.isFinite() }?.let {
            sb.append("، وسرعة الرياح ${it.roundToInt()} كيلومتر في الساعة")
        }
        sb.append(".")
        if (data.highC?.isFinite() == true && data.lowC?.isFinite() == true) {
            sb.append(
                " العظمى النهاردة ${data.highC.roundToInt()}" +
                    " والصغرى ${data.lowC.roundToInt()}."
            )
        }
        data.rainChancePct?.let {
            sb.append(
                if (it <= 5) " واحتمال المطر النهاردة شبه معدوم."
                else " واحتمال المطر النهاردة $it%."
            )
        }
        return sb.toString()
    }

    /** WMO weather codes (Open-Meteo) in plain Egyptian Arabic. */
    private fun weatherDescription(code: Int): String = when (code) {
        0 -> "صافي والشمس طالعة"
        1 -> "صافي غالباً"
        2 -> "فيه غيوم متفرقة"
        3 -> "غائم"
        45, 48 -> "فيه شبورة"
        51, 53, 55 -> "فيه رذاذ خفيف"
        56, 57 -> "فيه رذاذ متجمد"
        61 -> "فيه مطر خفيف"
        63 -> "فيه مطر"
        65 -> "فيه مطر غزير"
        66, 67 -> "فيه مطر متجمد"
        71 -> "فيه تلج خفيف"
        73 -> "فيه تلج"
        75 -> "فيه تلج كثيف"
        77 -> "فيه حبيبات تلج"
        80 -> "فيه زخات مطر خفيفة"
        81 -> "فيه زخات مطر"
        82 -> "فيه زخات مطر غزيرة"
        85, 86 -> "فيه زخات تلج"
        95 -> "فيه عاصفة رعدية"
        96, 99 -> "فيه عاصفة رعدية مع بَرَد"
        else -> "مش واضح وصفه"
    }

    // ----------------------------------------------------------------
    // Cache (SharedPreferences, key = kind + coordinates + date)
    // ----------------------------------------------------------------

    private fun cacheKey(kind: String, lat: Double, lon: Double, dateKey: String): String =
        "$kind|${keyCoord(lat)}|${keyCoord(lon)}|$dateKey"

    private fun cachePrefix(kind: String, lat: Double, lon: Double): String =
        "$kind|${keyCoord(lat)}|${keyCoord(lon)}|"

    private fun cacheWeather(lat: Double, lon: Double, data: WeatherData) {
        val store = prefs ?: return
        // JSONObject.put(Double) throws on NaN/Infinity; a cache
        // write must never crash the spoken answer.
        if (!data.tempC.isFinite() || !data.feelsLikeC.isFinite()) return
        val json = try {
            val obj = JSONObject()
                .put("tempC", data.tempC)
                .put("feelsLikeC", data.feelsLikeC)
                .put("weatherCode", data.weatherCode)
                .put("fetchedAtMs", data.fetchedAtMs)
            data.humidityPct?.let { obj.put("humidityPct", it) }
            data.windKmh?.takeIf { it.isFinite() }
                ?.let { obj.put("windKmh", it) }
            data.highC?.takeIf { it.isFinite() }
                ?.let { obj.put("highC", it) }
            data.lowC?.takeIf { it.isFinite() }
                ?.let { obj.put("lowC", it) }
            data.rainChancePct?.let { obj.put("rainChancePct", it) }
            obj
        } catch (_: Exception) {
            return
        }
        val key = cacheKey("weather", lat, lon, dateKey(data.fetchedAtMs))
        store.edit().putString(key, json.toString()).apply()
        pruneCache(store)
    }

    private fun latestCachedWeather(lat: Double, lon: Double): WeatherData? {
        val store = prefs ?: return null
        val prefix = cachePrefix("weather", lat, lon)
        var best: WeatherData? = null
        for ((key, value) in store.all) {
            if (!key.startsWith(prefix) || value !is String) continue
            val parsed = try {
                val json = JSONObject(value)
                val tempC = json.getDouble("tempC")
                val feels = json.optDouble("feelsLikeC", tempC)
                val fetchedAt = json.getLong("fetchedAtMs")
                if (!tempC.isFinite() || tempC !in -90.0..60.0 ||
                    !feels.isFinite() || feels !in -90.0..60.0 ||
                    fetchedAt <= 0L
                ) {
                    null
                } else {
                    WeatherData(
                        tempC = tempC,
                        feelsLikeC = feels,
                        humidityPct = if (json.has("humidityPct"))
                            json.optInt("humidityPct").takeIf { it in 0..100 }
                        else null,
                        windKmh = if (json.has("windKmh"))
                            json.optDouble("windKmh")
                                .takeIf { it.isFinite() && it in 0.0..500.0 }
                        else null,
                        weatherCode = json.optInt("weatherCode", -1),
                        highC = if (json.has("highC"))
                            json.optDouble("highC")
                                .takeIf { it.isFinite() && it in -90.0..60.0 }
                        else null,
                        lowC = if (json.has("lowC"))
                            json.optDouble("lowC")
                                .takeIf { it.isFinite() && it in -90.0..60.0 }
                        else null,
                        rainChancePct = if (json.has("rainChancePct"))
                            json.optInt("rainChancePct").takeIf { it in 0..100 }
                        else null,
                        fetchedAtMs = fetchedAt
                    )
                }
            } catch (e: Exception) {
                null
            }
            val currentBest = best
            if (parsed != null &&
                (currentBest == null || parsed.fetchedAtMs > currentBest.fetchedAtMs)
            ) {
                best = parsed
            }
        }
        return best
    }

    private fun cachePrayerDay(lat: Double, lon: Double, day: PrayerDay) {
        val store = prefs ?: return
        val timings = JSONObject()
        for ((key, minutes) in day.minutes) timings.put(key, minutes)
        val json = JSONObject()
            .put("dateKey", day.dateKey)
            .put("fetchedAtMs", day.fetchedAtMs)
            .put("minutes", timings)
        store.edit()
            .putString(cacheKey("prayer", lat, lon, day.dateKey), json.toString())
            .apply()
        pruneCache(store)
    }

    private fun cachedPrayerDay(
        lat: Double,
        lon: Double,
        dateKey: String
    ): PrayerDay? {
        val raw = prefs?.getString(cacheKey("prayer", lat, lon, dateKey), null)
            ?: return null
        return parseCachedPrayerDay(raw)
    }

    private fun latestCachedPrayerDay(lat: Double, lon: Double): PrayerDay? {
        val store = prefs ?: return null
        val prefix = cachePrefix("prayer", lat, lon)
        var best: PrayerDay? = null
        for ((key, value) in store.all) {
            if (!key.startsWith(prefix) || value !is String) continue
            val parsed = parseCachedPrayerDay(value) ?: continue
            val currentBest = best
            if (currentBest == null || parsed.fetchedAtMs > currentBest.fetchedAtMs) {
                best = parsed
            }
        }
        return best
    }

    private fun parseCachedPrayerDay(raw: String): PrayerDay? {
        return try {
            val json = JSONObject(raw)
            val timings = json.getJSONObject("minutes")
            val minutes = mutableMapOf<String, Int>()
            val knownKeys = PRAYERS.map { it.key }.toSet()
            val keys = timings.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key !in knownKeys) continue
                val value = timings.getInt(key)
                if (value !in 0..1439) return null
                minutes[key] = value
            }
            // Same bar as the network fetch: Fajr and Isha are the
            // anchors; a cache without them is not a usable schedule
            // (it previously made "next prayer" claim Isha is now).
            if (!minutes.containsKey("Fajr") || !minutes.containsKey("Isha")) {
                null
            } else {
                val fetchedAt = json.getLong("fetchedAtMs")
                if (fetchedAt <= 0L) {
                    null
                } else {
                    PrayerDay(
                        dateKey = json.getString("dateKey"),
                        minutes = minutes,
                        fetchedAtMs = fetchedAt
                    )
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Drop cache entries older than a week so prefs stay tiny. */
    private fun pruneCache(store: SharedPreferences) {
        val cutoff = System.currentTimeMillis() - CACHE_MAX_AGE_MS
        val editor = store.edit()
        var changed = false
        for ((key, value) in store.all) {
            if (value !is String) continue
            if (!key.startsWith("weather|") && !key.startsWith("prayer|")) continue
            val fetchedAt = try {
                JSONObject(value).optLong("fetchedAtMs", 0L)
            } catch (e: Exception) {
                0L
            }
            // Missing/invalid stamps and far-future stamps are not
            // trustworthy cache; drop them with the expired ones.
            if (fetchedAt < cutoff ||
                fetchedAt > System.currentTimeMillis() + CACHE_MAX_AGE_MS
            ) {
                editor.remove(key)
                changed = true
            }
        }
        if (changed) editor.apply()
    }

    // ----------------------------------------------------------------
    // Small helpers
    // ----------------------------------------------------------------

    /** GET JSON, or null on any failure (offline, HTTP error, junk). */
    private suspend fun httpGetJson(url: String): JSONObject? =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "KaeniAssistant/1.0 (Android)")
                }
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    return@withContext null
                }
                // Bounded read: a malformed/huge body must not
                // exhaust memory. Weather/prayer JSON is kilobytes.
                val body = connection.inputStream.bufferedReader().use { reader ->
                    val sb = StringBuilder()
                    val buffer = CharArray(8192)
                    var tooBig = false
                    while (!tooBig) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        sb.append(buffer, 0, read)
                        if (sb.length > MAX_HTTP_BODY_CHARS) tooBig = true
                    }
                    if (tooBig) null else sb.toString()
                } ?: return@withContext null
                JSONObject(body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } finally {
                connection?.disconnect()
            }
        }

    /** URL coordinate, always with a dot decimal separator. */
    private fun coord(value: Double): String =
        String.format(Locale.US, "%.4f", value)

    /** Cache-key coordinate: ~100 m buckets, so GPS jitter still hits. */
    private fun keyCoord(value: Double): String =
        String.format(Locale.US, "%.3f", value)

    private fun dateKey(timeMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timeMs))

    /**
     * Epoch ms for a local wall-clock [minutesOfDay] on the date of
     * [baseMs] plus [addDays] calendar days. Calendar arithmetic
     * keeps the local time correct across DST transitions.
     */
    private fun wallClockMs(baseMs: Long, minutesOfDay: Int, addDays: Int): Long =
        Calendar.getInstance().apply {
            timeInMillis = baseMs
            add(Calendar.DAY_OF_YEAR, addDays)
            set(Calendar.HOUR_OF_DAY, minutesOfDay / 60)
            set(Calendar.MINUTE, minutesOfDay % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    /** Minutes since midnight -> "5:12" on a 12-hour clock. */
    private fun clock12(minutesSinceMidnight: Int): String {
        val normalized = ((minutesSinceMidnight % (24 * 60)) + 24 * 60) % (24 * 60)
        val hour24 = normalized / 60
        val minute = normalized % 60
        val hour12 = when {
            hour24 == 0 -> 12
            hour24 > 12 -> hour24 - 12
            else -> hour24
        }
        return "$hour12:${minute.toString().padStart(2, '0')}"
    }

    /** "يوم 28/12/2026 الساعة 3 و20 دقيقة العصر" for stale notes. */
    private fun staleWhen(fetchedAtMs: Long): String {
        val date = SimpleDateFormat("d/M/yyyy", Locale.US).format(Date(fetchedAtMs))
        return "يوم $date الساعة ${ArabicText.spokenTime(fetchedAtMs)}"
    }
}