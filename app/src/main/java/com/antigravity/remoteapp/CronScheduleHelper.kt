package com.antigravity.remoteapp

import java.util.TimeZone

/** Pure Kotlin cron builder, parser, validator, and Chinese natural-language formatter. */
object CronScheduleHelper {

    enum class Cadence { HOURLY, DAILY, WEEKLY, CUSTOM }

    data class ScheduleSpec(
        val cadence: Cadence = Cadence.DAILY,
        val hour: Int = 9,
        val minute: Int = 0,
        val weekdays: Set<Int> = setOf(1, 2, 3, 4, 5), // 1=Mon .. 6=Sat, 0=Sun
        val customCron: String = "0 9 * * *",
        val timezone: String = defaultTimezone()
    )

    private val CRON_5_REGEX = Regex("^\\S+\\s+\\S+\\s+\\S+\\s+\\S+\\s+\\S+$")

    fun defaultTimezone(): String =
        TimeZone.getDefault().id?.takeIf { it.isNotBlank() } ?: "Asia/Shanghai"

    fun isValidCron(raw: String): Boolean {
        val cleaned = stripTzPrefix(raw).trim().replace(Regex("\\s+"), " ")
        return CRON_5_REGEX.matches(cleaned)
    }

    fun stripTzPrefix(raw: String): String {
        val t = raw.trim()
        return if (t.startsWith("CRON_TZ=") || t.startsWith("TZ=")) {
            t.substringAfter(' ', "").trim()
        } else {
            t
        }
    }

    fun buildCron(spec: ScheduleSpec): String {
        val m = spec.minute.coerceIn(0, 59)
        val h = spec.hour.coerceIn(0, 23)
        return when (spec.cadence) {
            Cadence.HOURLY -> "$m * * * *"
            Cadence.DAILY -> "$m $h * * *"
            Cadence.WEEKLY -> {
                val days = spec.weekdays.filter { it in 0..6 }.sorted()
                val dow = when {
                    days.isEmpty() -> "1"
                    days == listOf(1, 2, 3, 4, 5) -> "1-5"
                    days == listOf(0, 6) -> "0,6"
                    days.size == 7 -> "*"
                    else -> days.joinToString(",")
                }
                "$m $h * * $dow"
            }
            Cadence.CUSTOM -> stripTzPrefix(spec.customCron).replace(Regex("\\s+"), " ").ifBlank { "0 9 * * *" }
        }
    }

    fun parseCron(rawCron: String, timezone: String = defaultTimezone()): ScheduleSpec {
        val bare = stripTzPrefix(rawCron).replace(Regex("\\s+"), " ").trim()
        val parts = bare.split(" ")
        if (parts.size != 5) {
            return ScheduleSpec(cadence = Cadence.CUSTOM, customCron = bare.ifBlank { "0 9 * * *" }, timezone = timezone)
        }
        val min = parts[0].toIntOrNull()
        val hr = parts[1].toIntOrNull()
        val dom = parts[2]
        val mon = parts[3]
        val dow = parts[4]
        if (min != null && min in 0..59 && parts[1] == "*" && dom == "*" && mon == "*" && dow == "*") {
            return ScheduleSpec(cadence = Cadence.HOURLY, minute = min, customCron = bare, timezone = timezone)
        }
        if (min != null && min in 0..59 && hr != null && hr in 0..23 && dom == "*" && mon == "*") {
            if (dow == "*") {
                return ScheduleSpec(cadence = Cadence.DAILY, hour = hr, minute = min, customCron = bare, timezone = timezone)
            }
            val parsedDays = parseWeekdays(dow)
            if (parsedDays != null && parsedDays.isNotEmpty()) {
                return ScheduleSpec(
                    cadence = Cadence.WEEKLY,
                    hour = hr,
                    minute = min,
                    weekdays = parsedDays,
                    customCron = bare,
                    timezone = timezone
                )
            }
        }
        return ScheduleSpec(cadence = Cadence.CUSTOM, customCron = bare, timezone = timezone)
    }

    private fun parseWeekdays(dow: String): Set<Int>? {
        val out = LinkedHashSet<Int>()
        for (token in dow.split(",")) {
            val t = token.trim()
            if (t.contains("-")) {
                val range = t.split("-")
                if (range.size != 2) return null
                val a = range[0].toIntOrNull() ?: return null
                val b = range[1].toIntOrNull() ?: return null
                if (a !in 0..7 || b !in 0..7 || a > b) return null
                for (d in a..b) out.add(if (d == 7) 0 else d)
            } else {
                val v = t.toIntOrNull() ?: return null
                if (v !in 0..7) return null
                out.add(if (v == 7) 0 else v)
            }
        }
        return out
    }

    fun formatTime(hour: Int, minute: Int): String =
        "%02d:%02d".format(hour.coerceIn(0, 23), minute.coerceIn(0, 59))

    fun describeEn(spec: ScheduleSpec): String {
        val tz = spec.timezone.ifBlank { defaultTimezone() }
        val time = formatTime(spec.hour, spec.minute)
        val body = when (spec.cadence) {
            Cadence.HOURLY -> if (spec.minute == 0) "Hourly at :00" else "Hourly at :%02d".format(spec.minute)
            Cadence.DAILY -> "Daily at $time"
            Cadence.WEEKLY -> {
                val days = spec.weekdays.filter { it in 0..6 }.sorted()
                val label = when {
                    days == listOf(1, 2, 3, 4, 5) -> "Weekdays"
                    days == listOf(0, 6) -> "Weekends"
                    days.size == 7 -> "Daily"
                    days.isEmpty() -> "Mon"
                    else -> days.joinToString(", ") { weekdayEn(it) }
                }
                "$label at $time"
            }
            Cadence.CUSTOM -> "Custom (${stripTzPrefix(spec.customCron)})"
        }
        return "$body · $tz"
    }

    fun describeCronEn(rawCron: String, timezone: String = defaultTimezone()): String {
        if (rawCron.isBlank()) return "No schedule"
        return describeEn(parseCron(rawCron, timezone))
    }

    private fun weekdayEn(d: Int): String = when (d) {
        0 -> "Sun"
        1 -> "Mon"
        2 -> "Tue"
        3 -> "Wed"
        4 -> "Thu"
        5 -> "Fri"
        6 -> "Sat"
        else -> "D$d"
    }

    fun describeZh(spec: ScheduleSpec): String {
        val tz = spec.timezone.ifBlank { defaultTimezone() }
        val time = formatTime(spec.hour, spec.minute)
        val body = when (spec.cadence) {
            Cadence.HOURLY -> if (spec.minute == 0) "每小时整点" else "每小时第 ${spec.minute} 分"
            Cadence.DAILY -> "每天 $time"
            Cadence.WEEKLY -> {
                val days = spec.weekdays.filter { it in 0..6 }.sorted()
                val label = when {
                    days == listOf(1, 2, 3, 4, 5) -> "工作日（周一至周五）"
                    days == listOf(0, 6) -> "每周末（周六、周日）"
                    days.size == 7 -> "每天"
                    days.isEmpty() -> "每周一"
                    else -> "每" + days.joinToString("、") { weekdayZh(it) }
                }
                "$label $time"
            }
            Cadence.CUSTOM -> "自定义 (${stripTzPrefix(spec.customCron)})"
        }
        return "$body · $tz"
    }

    fun describeCronZh(rawCron: String, timezone: String = defaultTimezone()): String {
        if (rawCron.isBlank()) return "未设置定时"
        return describeZh(parseCron(rawCron, timezone))
    }

    private fun weekdayZh(d: Int): String = when (d) {
        0 -> "周日"
        1 -> "周一"
        2 -> "周二"
        3 -> "周三"
        4 -> "周四"
        5 -> "周五"
        6 -> "周六"
        else -> "周$d"
    }
}
