package com.carspot.player.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DiagnosticsLog(private val maxEntries: Int = 100) {
    private val entries = ArrayDeque<String>(maxEntries)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun add(tag: String, message: String) {
        val ts = timeFormat.format(Date())
        val line = "$ts [$tag] $message"
        if (entries.size >= maxEntries) {
            entries.removeFirst()
        }
        entries.addLast(line)
    }

    @Synchronized
    fun snapshot(): String {
        if (entries.isEmpty()) return "No diagnostic events recorded yet."
        return entries.joinToString("\n")
    }
}
