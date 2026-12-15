@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.gggateway.gateway

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.Reader
import java.io.SequenceInputStream
import java.util.Collections

data class CapturePreview(
    val traffic: CapturedTraffic,
    val clientRequestTruncated: Boolean,
    val truncatedWireIndices: Set<Int> = emptySet(),
)

private const val PREVIEW_CHARS = 24_000
private const val CLIENT_REQUEST_BODY = "clientRequestBody"

internal fun FileInputStream.readPreview(checkActive: () -> Unit): CapturePreview {
    val cursor = CaptureCursor(this, checkActive)
    val slices = mutableListOf<InputStream>()
    val sample = CharArray(PREVIEW_CHARS + 1)
    var start = 0L
    var clientTruncated = false
    val truncatedWires = mutableSetOf<Int>()
    cursor.scanRequests { field, index ->
        val count = field.decoded.readUpTo(sample)
        if (count > PREVIEW_CHARS) {
            if (index == null) clientTruncated = true else truncatedWires += index
            field.bytes.drain()
            val visible = if (sample[PREVIEW_CHARS - 1].isHighSurrogate()) PREVIEW_CHARS - 1 else PREVIEW_CHARS
            slices += CaptureSlice(this, start, field.start)
            slices += JsonPrimitive(String(sample, 0, visible)).toString().byteInputStream()
            start = cursor.position
        }
        false
    }
    slices += CaptureSlice(this, start, channel.size())
    val traffic = SequenceInputStream(Collections.enumeration(slices)).use { gatewayJson.decodeFromStream<CapturedTraffic>(it) }
    return CapturePreview(traffic, clientTruncated, truncatedWires)
}

internal fun FileInputStream.openClientRequestBody(checkActive: () -> Unit): Reader? =
    CaptureCursor(this, checkActive).scanRequests { _, index -> index == null }?.decoded

internal fun FileInputStream.openWireBody(roundIndex: Int, checkActive: () -> Unit): Reader? =
    CaptureCursor(this, checkActive).scanRequests { _, index -> index == roundIndex }?.decoded

private fun Reader.readUpTo(chars: CharArray): Int {
    var count = 0
    while (count < chars.size) {
        val received = read(chars, count, chars.size - count)
        if (received < 0) break
        count += received
    }
    return count
}

// The slices borrow the same open file. Each sets its position at its first read.
private class CaptureSlice(private val file: FileInputStream, start: Long, private val end: Long) : InputStream() {
    private var position = start
    private var started = false

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= end) return -1
        seek()
        return file.read(bytes, offset, minOf(length.toLong(), end - position).toInt()).also { if (it > 0) position += it }
    }

    override fun read(): Int {
        if (position >= end) return -1
        seek()
        return file.read().also { if (it >= 0) position++ }
    }

    private fun seek() {
        if (!started) {
            file.channel.position(position)
            started = true
        }
    }
}

private class CaptureCursor(private val input: InputStream, private val checkActive: () -> Unit) {
    private val buffer = ByteArray(64 * 1024)
    private var available = 0
    private var index = 0
    var position = 0L
        private set

    fun read(): Int {
        if (index >= available) {
            checkActive()
            available = input.read(buffer)
            index = 0
            if (available <= 0) return -1
        }
        position++
        return buffer[index++].toInt() and 0xff
    }

    private fun token(): Int {
        var current = read()
        while (current == ' '.code || current == '\n'.code || current == '\r'.code || current == '\t'.code) current = read()
        return current
    }

    // null identifies the client, -1 a single upstream wire, and 0..n a wire
    // inside upstreamRounds. Never match an arbitrary nested field by name.
    fun scanRequests(select: (RequestField, Int?) -> Boolean): RequestField? {
        if (token() != '{'.code) throw IOException("Invalid capture")
        return scanObject(null, select)
    }

    private fun scanObject(round: Int?, select: (RequestField, Int?) -> Boolean): RequestField? {
        var next = token()
        while (next == '"'.code) {
            val name = JsonStringContents(QuotedBytes(this).bufferedReader())
            val key = CharArray(32)
            val field = String(key, 0, name.readUpTo(key))
            while (name.read() >= 0) { /* Finish consuming the field name. */ }
            if (token() != ':'.code) throw IOException("Invalid capture field")
            val first = token()
            val client = round == null && field == CLIENT_REQUEST_BODY
            val wire = if (round == null) field == "upstreamWireBody" else field == "wireBody"
            next = when {
                (client || wire) && first == '"'.code -> {
                    val request = RequestField(position - 1, QuotedBytes(this))
                    if (select(request, if (client) null else round ?: -1)) return request
                    request.bytes.drain()
                    token()
                }
                round == null && field == "upstreamRounds" && first == '['.code -> {
                    var item = token()
                    var i = 0
                    while (item != ']'.code) {
                        if (item != '{'.code) throw IOException("Invalid capture round")
                        scanObject(i++, select)?.let { return it }
                        item = token()
                        if (item == ','.code) item = token() else if (item != ']'.code) throw IOException("Invalid rounds")
                    }
                    token()
                }
                else -> skipValue(first)
            }
            if (next == '}'.code) return null
            if (next != ','.code) throw IOException("Invalid capture object")
            next = token()
        }
        if (next == '}'.code) return null
        throw IOException("Invalid capture field name")
    }

    private fun skipValue(first: Int): Int {
        if (first == '"'.code) {
            QuotedBytes(this).drain()
            return token()
        }
        if (first == '{'.code || first == '['.code) {
            var depth = 1
            while (depth > 0) {
                when (read()) {
                    '"'.code -> QuotedBytes(this).drain()
                    '{'.code, '['.code -> depth++
                    '}'.code, ']'.code -> depth--
                    -1 -> throw IOException("Incomplete capture")
                }
            }
            return token()
        }
        var current = first
        while (current >= 0 && current != ','.code && current != '}'.code) current = read()
        return current
    }
}

private class RequestField(val start: Long, val bytes: QuotedBytes) {
    val decoded: Reader = JsonStringContents(bytes.bufferedReader())
}

// Stop at the matching quote so the UTF-8 reader cannot read ahead into the next field.
private class QuotedBytes(private val source: CaptureCursor) : InputStream() {
    private var ended = false
    private var escaped = false

    override fun read(): Int {
        if (ended) return -1
        val byte = source.read()
        if (byte < 0) throw IOException("Incomplete capture string")
        if (!escaped && byte == '"'.code) {
            ended = true
            return -1
        }
        escaped = !escaped && byte == '\\'.code
        return byte
    }

    fun drain() {
        while (read() >= 0) { /* Discard the remaining bytes. */ }
    }
}

private class JsonStringContents(private val source: Reader) : Reader() {
    override fun read(): Int {
        val next = source.read()
        if (next != '\\'.code) return next
        return when (val escape = source.read()) {
            '"'.code, '/'.code, '\\'.code -> escape
            'b'.code -> '\b'.code
            'f'.code -> '\u000c'.code
            'n'.code -> '\n'.code
            'r'.code -> '\r'.code
            't'.code -> '\t'.code
            'u'.code -> {
                var value = 0
                repeat(4) {
                    val digit = Character.digit(source.read(), 16)
                    if (digit < 0) throw IOException("Invalid Unicode escape in capture")
                    value = value * 16 + digit
                }
                value
            }
            else -> throw IOException("Invalid escape in capture")
        }
    }

    override fun read(chars: CharArray, offset: Int, length: Int): Int {
        for (index in 0 until length) {
            val next = read()
            if (next < 0) return if (index == 0) -1 else index
            chars[offset + index] = next.toChar()
        }
        return length
    }

    override fun close() = source.close()
}
