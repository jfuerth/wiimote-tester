package io.github.jfuerth.wiimotetester

import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Splits the dongle's serial byte stream into lines and parses the JSON messages
 * in them (see PROTOCOL.md). Lines can also carry Bluepad32 log text or boot
 * noise, so each line is read from its first `{"t":` onwards.
 *
 * Not thread-safe: feed it from a single thread.
 */
class LineAssembler(private val onMessage: (JSONObject) -> Unit) {
    private val line = ByteArrayOutputStream()

    fun feed(data: ByteArray) {
        for (b in data) {
            if (b == NEWLINE) {
                val text = line.toString("UTF-8") // toString(Charset) needs API 33
                line.reset()
                parseLine(text)?.let(onMessage)
            } else if (line.size() < MAX_LINE) {
                line.write(b.toInt())
            }
        }
    }

    companion object {
        private const val NEWLINE = '\n'.code.toByte()
        private const val MAX_LINE = 4096

        fun parseLine(text: String): JSONObject? {
            val start = text.indexOf("{\"t\":")
            if (start < 0) return null
            return try {
                JSONObject(text.substring(start).trim())
            } catch (e: JSONException) {
                null
            }
        }
    }
}
