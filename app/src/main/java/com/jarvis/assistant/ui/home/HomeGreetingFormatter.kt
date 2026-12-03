package com.jarvis.assistant.ui.home

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

enum class TimeOfDayPhase {
    EARLY_MORNING,
    MORNING,
    NOON,
    AFTERNOON,
    EVENING,
    NIGHT
}

/**
 * Pure Kotlin helper for real-time time-of-day Home greetings, live clock formatting,
 * phase badges (Morning / Noon / Afternoon / Evening / Night), and interactive briefings.
 */
object HomeGreetingFormatter {

    fun resolvePhase(hourOfDay: Int): TimeOfDayPhase {
        val h = ((hourOfDay % 24) + 24) % 24
        return when (h) {
            in 5..7 -> TimeOfDayPhase.EARLY_MORNING
            in 8..11 -> TimeOfDayPhase.MORNING
            in 12..13 -> TimeOfDayPhase.NOON
            in 14..16 -> TimeOfDayPhase.AFTERNOON
            in 17..20 -> TimeOfDayPhase.EVENING
            else -> TimeOfDayPhase.NIGHT
        }
    }

    fun getTimeGreeting(hourOfDay: Int): String {
        val h = ((hourOfDay % 24) + 24) % 24
        return when (h) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            in 17..20 -> "Good evening"
            else -> "Good night"
        }
    }

    fun getPhaseBadgeLabel(hourOfDay: Int): String =
        when (resolvePhase(hourOfDay)) {
            TimeOfDayPhase.EARLY_MORNING -> "DAWN"
            TimeOfDayPhase.MORNING -> "MORNING"
            TimeOfDayPhase.NOON -> "NOON"
            TimeOfDayPhase.AFTERNOON -> "AFTERNOON"
            TimeOfDayPhase.EVENING -> "EVENING"
            TimeOfDayPhase.NIGHT -> "NIGHT"
        }

    fun getGreetingSubtitle(hourOfDay: Int): String {
        val h = ((hourOfDay % 24) + 24) % 24
        return when (h) {
            in 5..11 -> "Good morning • Systems ready"
            in 12..16 -> "Good afternoon • Ready to execute"
            in 17..20 -> "Good evening • Assistant online"
            else -> "Night watch • Ready when you are"
        }
    }

    fun getCompanionStatusSubtitle(hourOfDay: Int): String {
        return when (resolvePhase(hourOfDay)) {
            TimeOfDayPhase.EARLY_MORNING -> "Morning start • Fresh focus & systems ready"
            TimeOfDayPhase.MORNING -> "Morning briefing • Systems ready"
            TimeOfDayPhase.NOON -> "Midday Noon • Peak execution mode"
            TimeOfDayPhase.AFTERNOON -> "Afternoon focus • Ready to execute"
            TimeOfDayPhase.EVENING -> "Evening mode • Assistant online"
            TimeOfDayPhase.NIGHT -> "Night watch • Calm standby ready"
        }
    }

    fun formatGreeting(hourOfDay: Int, userName: String): String {
        val cleanName = userName.trim().ifBlank { "Sajjat" }
        val displayName = cleanName.split(Regex("\\s+")).take(2).joinToString(" ")
        return "Welcome back, $displayName"
    }

    fun formatTimeGreetingHeader(hourOfDay: Int, userName: String): String {
        val cleanName = userName.trim().ifBlank { "Sajjat" }
        val displayName = cleanName.split(Regex("\\s+")).take(2).joinToString(" ")
        return "${getTimeGreeting(hourOfDay)},\n$displayName"
    }

    fun formatLiveClock(calendar: Calendar, locale: Locale = Locale.getDefault()): String {
        val fmt = SimpleDateFormat("h:mm a", locale)
        fmt.timeZone = calendar.timeZone
        return fmt.format(calendar.time)
    }

    fun formatLiveDate(calendar: Calendar, locale: Locale = Locale.getDefault()): String {
        val fmt = SimpleDateFormat("EEEE, MMM d", locale)
        fmt.timeZone = calendar.timeZone
        return fmt.format(calendar.time)
    }

    fun buildInteractiveBriefing(
        calendar: Calendar,
        userName: String,
        weatherSummary: String?
    ): String {
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val cleanName = userName.trim().ifBlank { "Sajjat" }
        val firstName = cleanName.split(Regex("\\s+")).firstOrNull().orEmpty().ifBlank { cleanName }
        val phaseLine = getTimeGreeting(hour)
        val clockLine = formatLiveClock(calendar)
        val weatherPart = weatherSummary?.takeIf { it.isNotBlank() && !it.contains("--") }
            ?.let { " Current weather is $it." }
            .orEmpty()
        return "$phaseLine, $firstName. It is $clockLine.${weatherPart} All JARVIS systems are online and ready."
    }
}
