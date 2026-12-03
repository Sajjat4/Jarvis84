package com.jarvis.assistant.teaching

import java.util.Locale

/**
 * Pure-Kotlin policy for visual marking, coloring, circling, pointing, and continuous
 * object/finger tracking ("Aladdin Mode") over Screen Share or Vision Camera without
 * triggering web searches or Accessibility prompts.
 */
object VisualMarkingIntentPolicy {

    private val visualMarkKeywords = listOf(
        "মার্ক কর", "মার্ক করো", "মার্ক", "চিহ্নিত", "হাইলাইট", "রং কর", "রঙ কর", "কালার কর",
        "গোল কর", "গোল করে", "দাগ দাও", "দাগাও", "দাগিয়ে দাও", "দাগিয়ে দাও",
        "পয়েন্ট কর", "পয়েন্ট কর", "পয়েন্টার", "পয়েন্টার",
        "আঙুল", "আঙ্গুল", "হাত দিয়ে", "হাত দিয়ে", "যেখানে দেখাচ্ছি",
        "দেখাও তো", "দেখে মার্ক", "সব মার্ক", "যা দেখা যাচ্ছে", "স্ক্রিনে যা", "স্ক্রিন শেয়ার", "স্ক্রিন শেয়ার",
        "mark koro", "mark kore", "color koro", "highlight koro",
        "highlight", "mark this", "mark it", "mark all", "mark every", "mark whatever",
        "mark on screen", "circle this", "circle it", "color this", "point to", "point at", "pointer",
        "spotlight", "track this", "track my", "aladdin", "আলাদিন", "সিরিয়ালি", "সিরিয়ালি"
    )

    private val explicitWebSearchOverrides = listOf(
        "google search", "search google", "search online", "search the web", "গুগল সার্চ",
        "গুগলে সার্চ", "নেটে সার্চ", "ইন্টারনেটে খুঁজ", "ওয়েবে খুঁজ", "ওয়েবে খুঁজ", "সার্চ করে দাও"
    )

    private val continuousTrackingCues = listOf(
        "নড়লে", "নড়লে", "সরালে", "সরলে", "সাথে সাথে", "সঙ্গে সঙ্গে", "নতুন কিছু", "নতুন জিনিস",
        "সবকিছু", "যা যা দেখা", "যেইখানে", "যেখানে নিয়ে", "যেখানে নিয়ে", "সিরিয়ালি", "সিরিয়ালি",
        "ক্রমাগত", "লক্ষ্য রাখো", "ট্র্যাক", "হাত", "আঙুল", "আঙ্গুল",
        "track", "follow", "moving", "moves", "whenever i move", "keep marking",
        "new items", "anything new", "serial", "serially", "continuous", "continuously"
    )

    fun isVisualMarkingOrTrackingQuery(utterance: String): Boolean {
        val clean = utterance.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return false
        if (explicitWebSearchOverrides.any { clean.contains(it) }) return false
        return visualMarkKeywords.any { clean.contains(it) }
    }

    fun wantsContinuousTracking(utterance: String): Boolean {
        val clean = utterance.trim().lowercase(Locale.ROOT)
        if (clean.isBlank()) return false
        return continuousTrackingCues.any { clean.contains(it) } ||
            isVisualMarkingOrTrackingQuery(clean)
    }

    fun buildScreenAutoMarkPrompt(userInstruction: String): String {
        val trimmed = userInstruction.trim()
        return buildString {
            append(
                "Identify every relevant visible object, hand/fingertip, pen/pencil, text line, digit, icon, card, or UI target on this phone screen according to its physical shape. " +
                    "Return strict JSON only: " +
                    "{\"summary\":\"short Bengali note\",\"objects\":[{\"id\":\"obj_1\",\"label\":\"short name\"," +
                    "\"type\":\"finger_tip|small_object|elongated_object|book|table|object_box|line|word|digit|math_expression\"," +
                    "\"shape\":\"dot_with_ring|rounded_rect|circle|line_highlight|capsule|polygon\"," +
                    "\"angle_deg\":0.0,\"points\":[[0.0,0.0]],\"left\":0.0,\"top\":0.0,\"right\":0.0,\"bottom\":0.0}]}. " +
                    "Rules: " +
                    "(1) Do not cap the count when user asks to mark everything or multiple items; return distinct tight marks in natural reading/top-to-bottom order. " +
                    "(2) All coordinates MUST be normalized 0.0..1.0 tight around each item. " +
                    "(3) Use dot_with_ring for fingertips/dots, circle for small icons/words/digits, capsule with angle_deg for tilted pens/sticks, polygon for irregular/tilted objects, rounded_rect for cards/buttons/boxes."
            )
            if (trimmed.isNotBlank()) {
                append(" User request: $trimmed")
            }
        }
    }
}
