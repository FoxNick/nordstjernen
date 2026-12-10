/* Nordstjernen — in-memory render diagnostics ring buffer shown in-app. */

package org.nordstjernen.WebBrowser

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the most recent render-pipeline log lines in memory so they can be
 * shown and copied from the in-app diagnostics dialog on devices without adb.
 * Lines are mirrored to logcat under the same tag.
 */
object RenderLog {
    private const val CAPACITY = 400
    private val lines = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun i(tag: String, msg: String) {
        android.util.Log.i(tag, msg)
        synchronized(lines) {
            lines.addLast("${stamp.format(Date())} $msg")
            while (lines.size > CAPACITY) lines.removeFirst()
        }
    }

    fun dump(): String = synchronized(lines) { lines.joinToString("\n") }

    fun clear() = synchronized(lines) { lines.clear() }
}
