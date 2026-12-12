package local.ptbridge.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-memory ring of recent server events, shown on the status screen.
 * Never log secrets: no API keys, no full indexer URLs.
 */
object LogBuffer {

    private const val MAX_LINES = 50
    private val lines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(message: String) {
        lines.addLast(timeFormat.format(Date()) + "  " + message)
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    /** Newest first. */
    @Synchronized
    fun snapshot(): List<String> = lines.reversed()
}
