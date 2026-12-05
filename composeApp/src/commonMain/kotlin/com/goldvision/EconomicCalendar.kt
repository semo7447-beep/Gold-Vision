package com.goldvision

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// المواعيد الرسمية الحية لـ"أهم المواعيد": يجلبها التطبيق بنفسه من
// المصادر الرسمية، فحين يُعلَن موعد رسمياً يحلّ تلقائياً محل الموعد
// التقديري (الرمادي) بلا أي تحديث يدوي للكود:
// - تقويم مكتب العمل الأمريكي BLS (ملف iCal): NFP وCPI لأشهر قادمة
// - تقويم الفيدرالي الرسمي (federalreserve.gov): اجتماعات FOMC
// - تقويم Forex Factory الأسبوعي (JSON): كل التقارير الخمسة لهذا الأسبوع،
//   ومنه تحديداً Core PCE وGDP (لا يتوفر لهما مصدر رسمي سهل القراءة)
// كل مصدر مستقل: فشل أحدها (حجب/تغيّر صيغة) لا يوقف البقية، وآخر نتائج
// ناجحة تُحفظ محلياً فتبقى بلا إنترنت، وإن لم يتوفر شيء تبقى التقديرات
@Serializable
private data class StoredOfficialEvent(val tab: String, val epochMillis: Long)

private const val officialEventsStorageFile = "economic_calendar_official.json"
private const val officialEventsLastFetchFile = "economic_calendar_last_fetch.txt"
private const val OFFICIAL_REFRESH_INTERVAL_MILLIS = 12L * 60 * 60 * 1000 // مرتين يومياً
private const val DAY_MILLIS = 24L * 60 * 60 * 1000

private const val BLS_ICS_URL = "https://www.bls.gov/schedule/news_release/bls.ics"
private const val FED_CALENDAR_URL = "https://www.federalreserve.gov/monetarypolicy/fomccalendars.htm"
private const val FOREX_FACTORY_WEEK_URL = "https://nfs.faireconomy.media/ff_calendar_thisweek.json"

private const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0 Mobile Safari/537.36"

private val easternZone = TimeZone.of("America/New_York")

internal object EconomicCalendarLive {
    // لحظات الإصدار الرسمية لكل تبويب (تُقرأ من الشاشة وإشعارات التذكير)
    var officialEvents by mutableStateOf(loadStored())
        private set

    private val client = HttpClient {
        install(HttpTimeout) {
            requestTimeoutMillis = 15_000
        }
    }

    private fun loadStored(): Map<EconomicEventTab, List<Instant>> {
        val text = AppStorage.readText(officialEventsStorageFile) ?: return emptyMap()
        return try {
            Json.decodeFromString<List<StoredOfficialEvent>>(text)
                .mapNotNull { stored ->
                    val tab = EconomicEventTab.entries.firstOrNull { it.name == stored.tab } ?: return@mapNotNull null
                    tab to Instant.fromEpochMilliseconds(stored.epochMillis)
                }
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, list) -> list.sorted() }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    // force: من سحب الشاشة للتحديث؛ وإلا مرة كل 12 ساعة على الأكثر
    suspend fun refresh(force: Boolean = false) {
        val now = Clock.System.now()
        val lastFetch = AppStorage.readText(officialEventsLastFetchFile)?.toLongOrNull()
        if (!force && lastFetch != null && now.toEpochMilliseconds() - lastFetch < OFFICIAL_REFRESH_INTERVAL_MILLIS) return
        AppStorage.writeText(officialEventsLastFetchFile, now.toEpochMilliseconds().toString())

        val fetched = mutableListOf<Pair<EconomicEventTab, Instant>>()
        fetchSource("BLS") { fetched += parseBlsIcs(download(BLS_ICS_URL)) }
        fetchSource("Fed") { fetched += parseFedCalendar(download(FED_CALENDAR_URL)) }
        fetchSource("ForexFactory") { fetched += parseForexFactoryWeek(download(FOREX_FACTORY_WEEK_URL)) }
        if (fetched.isEmpty()) return

        // دمج مع المحفوظ: موعد جديد قريب (±10 أيام) من موعد محفوظ لنفس
        // التقرير يعني أن الموعد تعدّل رسمياً، فيحل محله
        val merged = officialEvents.mapValues { it.value.toMutableList() }.toMutableMap()
        fetched.forEach { (tab, instant) ->
            val list = merged.getOrPut(tab) { mutableListOf() }
            list.removeAll { kotlin.math.abs(it.toEpochMilliseconds() - instant.toEpochMilliseconds()) < 10 * DAY_MILLIS }
            list += instant
        }
        // لا داعي لحفظ مواعيد قديمة مرّ عليها أكثر من شهر
        val cutoff = now.toEpochMilliseconds() - 31 * DAY_MILLIS
        val cleaned = merged
            .mapValues { (_, list) -> list.filter { it.toEpochMilliseconds() >= cutoff }.distinct().sorted() }
            .filterValues { it.isNotEmpty() }
        officialEvents = cleaned
        AppStorage.writeText(
            officialEventsStorageFile,
            Json.encodeToString(cleaned.flatMap { (tab, list) -> list.map { StoredOfficialEvent(tab.name, it.toEpochMilliseconds()) } })
        )
    }

    private suspend fun fetchSource(name: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            reportSilentError("EconomicCalendarLive $name failed: ${e.message}")
        }
    }

    private suspend fun download(url: String): String =
        client.get(url) {
            header(HttpHeaders.UserAgent, BROWSER_USER_AGENT)
            header(HttpHeaders.Accept, "*/*")
        }.bodyAsText()
}

// مواعيد رسمية حية لتبويب معيّن (فارغة إن لم يُجلب شيء بعد)
internal fun liveOfficialInstants(tab: EconomicEventTab): List<Instant> =
    EconomicCalendarLive.officialEvents[tab].orEmpty()

// ==================== BLS (ملف iCal) ====================
// أحداث مثل: SUMMARY:Employment Situation for November 2026
//            DTSTART;TZID=US-Eastern:20261204T083000
private fun parseBlsIcs(body: String): List<Pair<EconomicEventTab, Instant>> {
    if (!body.contains("BEGIN:VEVENT")) error("not an iCal file")
    // أسطر iCal الطويلة تُكمَل بسطر يبدأ بمسافة
    val unfolded = body.replace("\r\n", "\n").replace("\n ", "").replace("\n\t", "")
    val result = mutableListOf<Pair<EconomicEventTab, Instant>>()
    unfolded.split("BEGIN:VEVENT").drop(1).forEach { block ->
        val lines = block.substringBefore("END:VEVENT").lines()
        val summary = lines.firstOrNull { it.startsWith("SUMMARY") }?.substringAfter(":")?.trim() ?: return@forEach
        val tab = when {
            summary.startsWith("Employment Situation", ignoreCase = true) -> EconomicEventTab.NFP
            summary.startsWith("Consumer Price Index", ignoreCase = true) -> EconomicEventTab.CPI
            else -> return@forEach
        }
        val dtLine = lines.firstOrNull { it.startsWith("DTSTART") } ?: return@forEach
        parseIcsDateTime(dtLine)?.let { result += tab to it }
    }
    return result
}

private fun parseIcsDateTime(line: String): Instant? {
    val value = line.substringAfter(":").trim()
    val match = Regex("""^(\d{4})(\d{2})(\d{2})(?:T(\d{2})(\d{2})(\d{2})?)?(Z)?""").find(value) ?: return null
    val (y, mo, d, h, mi) = match.destructured
    val hour = h.toIntOrNull() ?: 8
    val minute = if (h.isEmpty()) 30 else (mi.toIntOrNull() ?: 0)
    val local = LocalDateTime(y.toInt(), mo.toInt(), d.toInt(), hour, minute)
    return if (match.groupValues[7] == "Z") local.toInstant(TimeZone.UTC) else local.toInstant(easternZone)
}

// ==================== الفيدرالي (صفحة HTML) ====================
// كل سنة بقسم عنوانه "2027 FOMC Meetings"، وفيه لكل اجتماع:
//   class="fomc-meeting__month ..."><strong>January</strong>
//   class="fomc-meeting__date ...">26-27*
// يوم القرار = آخر يوم بالاجتماع، والإعلان 2:00 ظهراً بتوقيت واشنطن
private val englishMonths = listOf(
    "january", "february", "march", "april", "may", "june",
    "july", "august", "september", "october", "november", "december"
)

private fun monthNumberOf(name: String): Int? {
    val key = name.trim().lowercase()
    if (key.length < 3) return null
    val index = englishMonths.indexOfFirst { it.startsWith(key.take(3)) }
    return if (index >= 0) index + 1 else null
}

private fun parseFedCalendar(html: String): List<Pair<EconomicEventTab, Instant>> {
    val yearHeading = Regex("""(\d{4})\s+FOMC\s+Meetings""")
    val meeting = Regex(
        """fomc-meeting__month[^>]*>\s*<strong>\s*([A-Za-z/]+)\s*</strong>.*?fomc-meeting__date[^>]*>\s*([0-9\-]+)""",
        RegexOption.DOT_MATCHES_ALL
    )
    val headings = yearHeading.findAll(html).toList()
    if (headings.isEmpty()) error("no FOMC year sections found")
    val result = mutableListOf<Pair<EconomicEventTab, Instant>>()
    headings.forEachIndexed { i, heading ->
        val year = heading.groupValues[1].toInt()
        val sectionEnd = headings.getOrNull(i + 1)?.range?.first ?: html.length
        val section = html.substring(heading.range.last + 1, sectionEnd)
        meeting.findAll(section).forEach { m ->
            // "Apr/May" مع "30-1": يوم القرار بالشهر الأخير
            val month = monthNumberOf(m.groupValues[1].substringAfterLast("/")) ?: return@forEach
            val day = m.groupValues[2].trim('-').substringAfterLast("-").toIntOrNull() ?: return@forEach
            try {
                result += EconomicEventTab.FOMC to LocalDateTime(year, month, day, 14, 0).toInstant(easternZone)
            } catch (e: Exception) {
                // تاريخ غير صالح بسبب تغيّر بصيغة الصفحة — يُتجاهل
            }
        }
    }
    return result
}

// ==================== Forex Factory (هذا الأسبوع، JSON) ====================
// [{"title":"Non-Farm Employment Change","country":"USD","date":"2026-12-04T08:30:00-05:00",...}]
private fun parseForexFactoryWeek(body: String): List<Pair<EconomicEventTab, Instant>> {
    val items = Json.parseToJsonElement(body) as? JsonArray ?: error("unexpected JSON")
    val result = mutableListOf<Pair<EconomicEventTab, Instant>>()
    items.forEach { element ->
        val obj = element.jsonObject
        if (obj["country"]?.jsonPrimitive?.content != "USD") return@forEach
        val title = obj["title"]?.jsonPrimitive?.content ?: return@forEach
        val tab = when {
            title.equals("Non-Farm Employment Change", ignoreCase = true) -> EconomicEventTab.NFP
            title.equals("CPI m/m", ignoreCase = true) -> EconomicEventTab.CPI
            title.equals("Core PCE Price Index m/m", ignoreCase = true) -> EconomicEventTab.CORE_PCE
            title.endsWith("GDP q/q", ignoreCase = true) -> EconomicEventTab.GDP
            title.equals("Federal Funds Rate", ignoreCase = true) -> EconomicEventTab.FOMC
            else -> return@forEach
        }
        val date = obj["date"]?.jsonPrimitive?.content ?: return@forEach
        try {
            result += tab to Instant.parse(date)
        } catch (e: Exception) {
            // صيغة تاريخ غير متوقعة — يُتجاهل هذا الحدث فقط
        }
    }
    return result
}
