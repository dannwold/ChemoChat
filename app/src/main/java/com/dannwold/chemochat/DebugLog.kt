package com.dannwold.chemochat

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bounded in-memory debug log the user can preview and share.
 * Never log message contents, keys, or safety numbers here.
 */
object DebugLog {
    private const val MAX_LINES = 500
    private val lines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun log(message: String) {
        val line = "${timeFormat.format(Date())} $message"
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")
}
