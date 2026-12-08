package com.bitperfect.core.utils

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLogger {
    private const val MAX_LOG_ENTRIES = 1000
    private val buffer = ArrayDeque<String>(MAX_LOG_ENTRIES)
    private val lock = Any()
    private val timestampFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // A callback for routing logs to other sinks, e.g., OpenTelemetry
    var logCallback: ((String, String, Int, Throwable?) -> Unit)? = null

    fun d(tag: String, message: String) {
        runCatching { Log.d(tag, message) }
        appendEntry("D", tag, message)
        logCallback?.invoke(tag, message, Log.DEBUG, null)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val stack = throwable?.let {
            runCatching { Log.getStackTraceString(it) }.getOrNull()?.takeIf { s -> s.isNotBlank() }
                ?: it.stackTraceToString()
        }
        val fullMessage = if (stack != null) "$message\n$stack" else message
        runCatching { Log.e(tag, fullMessage) }
        appendEntry("E", tag, fullMessage)
        logCallback?.invoke(tag, message, Log.ERROR, throwable)
    }

    fun i(tag: String, message: String) {
        runCatching { Log.i(tag, message) }
        appendEntry("I", tag, message)
        logCallback?.invoke(tag, message, Log.INFO, null)
    }

    @JvmOverloads
    fun w(tag: String, message: String, throwable: Throwable? = null) {
        val stack = throwable?.let {
            runCatching { Log.getStackTraceString(it) }.getOrNull()?.takeIf { s -> s.isNotBlank() }
                ?: it.stackTraceToString()
        }
        val fullMessage = if (stack != null) "$message\n$stack" else message
        runCatching { Log.w(tag, fullMessage) }
        appendEntry("W", tag, fullMessage)
        logCallback?.invoke(tag, message, Log.WARN, throwable)
    }

    fun getFormattedLogs(): String = synchronized(lock) {
        buffer.joinToString("\n")
    }

    fun getLogLineCount(): Int = synchronized(lock) {
        buffer.size
    }

    fun clearLogs() = synchronized(lock) {
        buffer.clear()
    }

    private fun appendEntry(level: String, tag: String, message: String) {
        synchronized(lock) {
            val timestamp = timestampFormat.format(Date())
            if (buffer.size >= MAX_LOG_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast("$timestamp $level/$tag: $message")
        }
    }
}
