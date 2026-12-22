package com.gggateway.gateway

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Minimal protobuf / gRPC-frame helpers for the Robin channel (Gemini mobile app backend).
 *
 * The upstream expects a custom gRPC-like HTTP/2 POST body made of three length-prefixed
 * messages and answers with length-prefixed protobuf frames. Only the handful of fields the
 * chat flow needs are modelled; unknown fields are ignored.
 */
internal data class RobinProtoField(
    val number: Int,
    val wire: Int,
    val payload: ByteArray = ByteArray(0),
    val varint: Long = 0L,
)

internal object RobinWire {
    const val MAX_MESSAGE_BYTES = 16 * 1024 * 1024
    const val MAX_FIELDS = 100_000
    const val CLIENT_VERSION = "1.135.1.1291"
    const val USER_AGENT = "Robin2API/1.0"
    const val CAPABILITY_USER_TIER = 529L

    fun varint(value: Long): ByteArray {
        var v = value
        val out = ByteArrayOutputStream(10)
        while (v and 0x7fL.inv() != 0L) {
            out.write(((v and 0x7fL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write((v and 0x7fL).toInt())
        return out.toByteArray()
    }

    fun fieldVarint(number: Int, value: Long): ByteArray =
        concat(varint((number.toLong() shl 3) or 0L), varint(value))

    fun fieldBytes(number: Int, payload: ByteArray): ByteArray =
        concat(varint((number.toLong() shl 3) or 2L), varint(payload.size.toLong()), payload)

    fun fieldString(number: Int, text: String): ByteArray =
        fieldBytes(number, text.toByteArray(StandardCharsets.UTF_8))

    fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var offset = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, offset, part.size)
            offset += part.size
        }
        return out
    }

    fun grpcFrame(payload: ByteArray): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = 0
        val size = payload.size
        out[1] = (size ushr 24).toByte()
        out[2] = (size ushr 16).toByte()
        out[3] = (size ushr 8).toByte()
        out[4] = size.toByte()
        System.arraycopy(payload, 0, out, 5, payload.size)
        return out
    }

    fun parse(data: ByteArray, limit: Int = MAX_MESSAGE_BYTES): List<RobinProtoField> {
        if (data.size > limit) throw IllegalArgumentException("protobuf message too large")
        val fields = ArrayList<RobinProtoField>()
        var pos = 0
        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            repeat(10) {
                if (pos >= data.size) throw IllegalArgumentException("truncated varint")
                val b = data[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("invalid varint")
        }
        while (pos < data.size) {
            if (fields.size >= MAX_FIELDS) throw IllegalArgumentException("too many protobuf fields")
            val key = readVarint()
            val number = (key ushr 3).toInt()
            val wire = (key and 7L).toInt()
            if (number <= 0) throw IllegalArgumentException("invalid field number")
            when (wire) {
                0 -> fields += RobinProtoField(number, wire, varint = readVarint())
                1 -> {
                    if (pos + 8 > data.size) throw IllegalArgumentException("truncated fixed64")
                    pos += 8
                    fields += RobinProtoField(number, wire)
                }
                2 -> {
                    val size = readVarint()
                    if (size < 0 || size > limit || pos + size > data.size) throw IllegalArgumentException("truncated bytes field")
                    val payload = data.copyOfRange(pos, pos + size.toInt())
                    pos += size.toInt()
                    fields += RobinProtoField(number, wire, payload)
                }
                5 -> {
                    if (pos + 4 > data.size) throw IllegalArgumentException("truncated fixed32")
                    pos += 4
                    fields += RobinProtoField(number, wire)
                }
                else -> throw IllegalArgumentException("unsupported wire type $wire")
            }
        }
        return fields
    }

    fun bytesField(fields: List<RobinProtoField>, number: Int): ByteArray? =
        fields.lastOrNull { it.number == number && it.wire == 2 }?.payload

    fun varintField(fields: List<RobinProtoField>, number: Int): Long? =
        fields.lastOrNull { it.number == number && it.wire == 0 }?.varint

    /** Client metadata attached to every RobinService call. */
    fun metadata(
        clientType: Long = 21,
        language: String = "en",
        instanceId: String = UUID.randomUUID().toString(),
        withTools: Boolean = false,
        subscriptionTier: Boolean = true,
    ): ByteArray {
        val caps = ByteArrayOutputStream()
        if (subscriptionTier) caps.write(varint(CAPABILITY_USER_TIER))
        if (withTools) {
            caps.write(varint(668))
            caps.write(varint(669))
        }
        val parts = ArrayList<ByteArray>()
        parts += fieldBytes(1, fieldVarint(1, 1)) // trigger type
        parts += fieldBytes(2, fieldString(1, language))
        parts += fieldBytes(3, fieldString(1, CLIENT_VERSION))
        parts += fieldVarint(4, clientType)
        parts += fieldString(7, language)
        parts += fieldVarint(5, 1) // UI source
        if (caps.size() > 0) parts += fieldBytes(6, fieldBytes(2, caps.toByteArray()))
        parts += fieldString(23, instanceId)
        return concat(*parts.toTypedArray())
    }

    /** Inner ClientGenerateRequest carried in frame 1 (field 1000 -> 1001 -> 1). */
    fun clientGenerate(
        userText: String,
        systemText: String,
        meta: ByteArray,
        modeCategory: Int?,
        thinkingLevel: Int?,
        smartSelection: Boolean,
    ): ByteArray {
        val parts = ArrayList<ByteArray>()
        parts += fieldBytes(1, fieldString(1, userText))
        parts += fieldBytes(13, meta)
        parts += fieldVarint(15, 1) // disable native client tools
        if (systemText.isNotBlank()) parts += fieldBytes(29, fieldString(4, systemText))
        parts += fieldVarint(55, 0) // no overage billing
        parts += fieldVarint(56, if (smartSelection) 1 else 0)
        if (modeCategory != null) parts += fieldVarint(47, modeCategory.toLong())
        if (thinkingLevel != null) parts += fieldVarint(48, thinkingLevel.toLong())
        return concat(*parts.toTypedArray())
    }

    /** Three gRPC frames expected by `RobinService/ProcessQuery`. */
    fun turnRequest(
        userText: String,
        systemText: String,
        modeCategory: Int?,
        thinkingLevel: Int?,
        meta: ByteArray = metadata(),
    ): ByteArray {
        val smart = modeCategory == null
        val template = clientGenerate(userText, systemText, meta, modeCategory, thinkingLevel, smart)
        val init = concat(
            fieldBytes(1, meta),
            fieldBytes(1001, fieldBytes(1, template)),
            fieldBytes(1004, ByteArray(0)),
        )
        val frame1 = grpcFrame(concat(fieldVarint(1, 1), fieldBytes(1000, init)))
        val frame2 = grpcFrame(concat(fieldVarint(1, 1), fieldBytes(1007, fieldString(1, userText))))
        val frame3 = grpcFrame(concat(fieldVarint(1, 1), fieldBytes(1007, fieldBytes(2, ByteArray(0)))))
        return concat(frame1, frame2, frame3)
    }

    fun subscriptionRequest(): ByteArray =
        fieldBytes(1, metadata(language = "en", withTools = false))

    fun deleteConversationRequest(conversationId: String): ByteArray = fieldString(1, conversationId)

    data class GenerateFrame(
        val text: String?,
        val completed: Boolean,
        val conversationId: String,
        val downgradeCode: Int?,
        val completenessState: Int? = null,
    )

    /** Decodes a ProcessQuery response frame (extension 1003 -> model response text). */
    fun decodeGenerate(frame: ByteArray): GenerateFrame? {
        if (frame.isEmpty()) return null
        val outer = runCatching { parse(frame) }.getOrNull() ?: return null
        val wrapper = bytesField(outer, 1003) ?: return null
        val wrapperFields = runCatching { parse(wrapper) }.getOrNull() ?: return null
        val client = bytesField(wrapperFields, 1) ?: return null
        val fields = runCatching { parse(client) }.getOrNull() ?: return null
        var text: String? = null
        var completeness: Int? = null
        bytesField(fields, 1)?.let { model ->
            val mf = runCatching { parse(model) }.getOrNull()
            completeness = mf?.let { varintField(it, 19)?.toInt() }
            val display = mf?.let { bytesField(it, 2) }
            if (display != null) {
                val df = runCatching { parse(display) }.getOrNull()
                val txt = df?.let { bytesField(it, 1) }
                if (txt != null) text = String(txt, StandardCharsets.UTF_8)
            }
        }
        val ids = bytesField(fields, 2)?.let { runCatching { parse(it) }.getOrNull() }
        val convId = ids?.let { bytesField(it, 1) }?.toString(StandardCharsets.UTF_8).orEmpty()
        val completed = varintField(fields, 9) == 1L
        val downgrade = varintField(fields, 31)?.toInt()
        return GenerateFrame(text, completed, convId, downgrade, completeness)
    }

    /** Delta between cumulative snapshots, tolerating small upstream revisions (ported from Robin2API). */
    fun revisedDelta(prev: String, next: String): String {
        if (next.isEmpty()) return ""
        if (prev.isEmpty()) return next
        if (next.startsWith(prev)) return next.substring(prev.length)
        if (prev.startsWith(next)) return ""
        var searchStart = (prev.length - 256).coerceAtLeast(0)
        while (searchStart < next.length && !isRuneStart(next[searchStart])) searchStart++
        for (win in intArrayOf(64, 32, 16)) {
            if (prev.length < win) continue
            var anchorStart = prev.length - win
            while (anchorStart < prev.length && !isRuneStart(prev[anchorStart])) anchorStart++
            val anchor = prev.substring(anchorStart)
            if (anchor.length < 8) continue
            if (searchStart < next.length) {
                val rel = next.lastIndexOf(anchor, startIndex = next.length - 1)
                if (rel >= searchStart) {
                    val after = rel + anchor.length
                    if (after <= next.length) return next.substring(after)
                }
            }
        }
        if (next.length > prev.length) {
            var pos = prev.length
            while (pos < next.length && !isRuneStart(next[pos])) pos++
            return next.substring(pos)
        }
        return ""
    }

    private fun isRuneStart(c: Char): Boolean = c.code and 0xC0 != 0x80
}

/** Incremental splitter for gRPC length-prefixed frames on the response stream. */
internal class RobinGrpcDecoder {
    private var header = ByteArray(5)
    private var headerFilled = 0
    private var expected = -1
    private val body = ByteArrayOutputStream()

    fun feed(chunk: ByteArray): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        var offset = 0
        while (offset < chunk.size) {
            if (expected < 0) {
                val take = minOf(5 - headerFilled, chunk.size - offset)
                System.arraycopy(chunk, offset, header, headerFilled, take)
                headerFilled += take
                offset += take
                if (headerFilled < 5) continue
                if (header[0].toInt() != 0) throw IllegalArgumentException("compressed gRPC frame unsupported")
                val size = ((header[1].toInt() and 0xff) shl 24) or ((header[2].toInt() and 0xff) shl 16) or
                    ((header[3].toInt() and 0xff) shl 8) or (header[4].toInt() and 0xff)
                if (size < 0 || size > RobinWire.MAX_MESSAGE_BYTES) throw IllegalArgumentException("gRPC frame too large")
                headerFilled = 0
                if (size == 0) {
                    frames += ByteArray(0)
                    continue
                }
                expected = size
                body.reset()
            } else {
                val need = expected - body.size()
                val take = minOf(need, chunk.size - offset)
                body.write(chunk, offset, take)
                offset += take
                if (body.size() == expected) {
                    frames += body.toByteArray()
                    body.reset()
                    expected = -1
                }
            }
        }
        return frames
    }

    fun finish() {
        if (headerFilled != 0 || expected >= 0) throw IllegalArgumentException("truncated gRPC frame stream")
    }
}
