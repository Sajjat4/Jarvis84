package com.jarvis.assistant.util

import com.google.gson.Gson
import com.google.gson.GsonBuilder

/**
 * Shared thread-safe Gson instances to avoid repeated reflection-cache allocations
 * across repositories, preferences, diagnostics, and video/orb modules.
 */
object GsonProvider {
    val shared: Gson by lazy { Gson() }

    val pretty: Gson by lazy {
        GsonBuilder().setPrettyPrinting().create()
    }

    val prettyNoHtmlEscape: Gson by lazy {
        GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    }
}
