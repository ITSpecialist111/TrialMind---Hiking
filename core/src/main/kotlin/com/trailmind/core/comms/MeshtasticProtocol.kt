package com.trailmind.core.comms

import com.trailmind.core.geo.LatLon
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlin.math.roundToInt

/** Independently implemented wire subset of the documented Meshtastic client API; no generated firmware code. */
object MeshProto {
    data class Field(val number: Int, val wire: Int, val value: Long = 0, val bytes: ByteArray = byteArrayOf())
    fun fields(data: ByteArray): List<Field> {
        require(data.size <= 512) { "Radio frame exceeds 512 bytes" }
        var pos = 0
        fun byte(): Int { require(pos < data.size) { "Truncated protobuf" }; return data[pos++].toInt() and 255 }
        fun varint(): Long {
            var value = 0L
            for (shift in 0..63 step 7) {
                val b = byte()
                require(shift != 63 || b <= 1) { "Protobuf varint overflow" }
                value = value or ((b and 127).toLong() shl shift)
                if (b < 128) return value
            }
            throw IllegalArgumentException("Invalid protobuf varint")
        }
        val out = ArrayList<Field>()
        while (pos < data.size) {
            val tag = varint()
            require(tag in 8..0xffffffffL) { "Invalid protobuf tag" }
            val number = (tag ushr 3).toInt()
            val wire = (tag and 7).toInt()
            when (wire) {
                0 -> out.add(Field(number, wire, varint()))
                1, 5 -> {
                    var value = 0L
                    repeat(if (wire == 1) 8 else 4) { value = value or (byte().toLong() shl (it * 8)) }
                    out.add(Field(number, wire, value))
                }
                2 -> {
                    val len = varint()
                    require(len in 0..(data.size - pos).toLong()) { "Truncated protobuf bytes" }
                    out.add(Field(number, wire, bytes = data.copyOfRange(pos, pos + len.toInt())))
                    pos += len.toInt()
                }
                else -> throw IllegalArgumentException("Unsupported protobuf wire type")
            }
        }
        return out
    }

    fun number(fields: List<Field>, n: Int, wire: Int = 0): Long? = fields.lastOrNull { it.number == n && it.wire == wire }?.value
    fun bytes(fields: List<Field>, n: Int): ByteArray? = fields.lastOrNull { it.number == n && it.wire == 2 }?.bytes
    fun text(data: ByteArray): String = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()

    class Writer {
        private val out = ByteArrayOutputStream()
        private fun raw(value: Long) {
            var v = value
            while (v and -128L != 0L) { out.write((v.toInt() and 127) or 128); v = v ushr 7 }
            out.write(v.toInt())
        }
        fun number(n: Int, value: Long): Writer { raw((n shl 3).toLong()); raw(value); return this }
        fun fixed(n: Int, value: Long): Writer {
            raw(((n shl 3) or 5).toLong())
            repeat(4) { out.write((value ushr (8 * it)).toInt() and 255) }
            return this
        }
        fun bytes(n: Int, value: ByteArray): Writer {
            raw(((n shl 3) or 2).toLong()); raw(value.size.toLong()); out.write(value); return this
        }
        fun build() = out.toByteArray()
    }
}

object MeshtasticProtocol {
    const val MAX_TEXT_BYTES = 200
    const val BROADCAST = 0xffffffffL
    data class Node(val id: Long, val name: String, val position: LatLon?, val positionTimeS: Long?)
    sealed interface Event {
        data class MyNode(val id: Long) : Event
        data class ConfigComplete(val id: Long) : Event
        data class NodeInfo(val node: Node) : Event
        data class Channel(val index: Int, val name: String, val security: String, val enabled: Boolean) : Event
        data class Text(val from: Long, val id: Long, val channel: Int, val text: String) : Event
        data class Position(val from: Long, val at: LatLon, val timeS: Long?) : Event
        data class Ack(val requestId: Long, val error: Long) : Event
        data class Queue(val id: Long, val error: Long) : Event
        data object Reboot : Event
    }

    fun configure(id: Long) = MeshProto.Writer().number(3, id).build()

    fun sendText(text: String, id: Long, channel: Int): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(text.isNotBlank() && bytes.size <= MAX_TEXT_BYTES) { "Text must be 1-$MAX_TEXT_BYTES UTF-8 bytes" }
        return packet(1, bytes, id, channel)
    }

    fun sendPosition(at: LatLon, timeS: Long, id: Long, channel: Int): ByteArray {
        require(at.isValid && timeS in 1..0xffffffffL)
        val position = MeshProto.Writer().fixed(1, (at.lat * 1e7).roundToInt().toLong())
            .fixed(2, (at.lon * 1e7).roundToInt().toLong()).fixed(4, timeS).number(5, 3).build()
        return packet(3, position, id, channel)
    }

    private fun packet(port: Long, payload: ByteArray, id: Long, channel: Int): ByteArray {
        require(id in 1..0xffffffffL && channel in 0..7)
        val data = MeshProto.Writer().number(1, port).bytes(2, payload).build()
        val mesh = MeshProto.Writer().fixed(2, BROADCAST).number(3, channel.toLong()).bytes(4, data)
            .fixed(6, id).number(9, 3).number(10, 1).build()
        return MeshProto.Writer().bytes(1, mesh).build()
    }

    fun read(data: ByteArray): Event? {
        val f = MeshProto.fields(data)
        fun nested(n: Int) = MeshProto.bytes(f, n)?.let(MeshProto::fields)
        MeshProto.number(f, 7)?.let { return Event.ConfigComplete(it) }
        if (MeshProto.number(f, 8) == 1L) return Event.Reboot
        nested(3)?.let { return Event.MyNode(MeshProto.number(it, 1) ?: 0) }
        nested(4)?.let {
            val id = MeshProto.number(it, 1) ?: return null
            val user = MeshProto.bytes(it, 2)?.let(MeshProto::fields).orEmpty()
            val name = MeshProto.bytes(user, 2)?.let(MeshProto::text)?.take(40) ?: "!${id.toString(16)}"
            val position = MeshProto.bytes(it, 3)?.let(::position)
            return Event.NodeInfo(Node(id, name, position?.first, position?.second))
        }
        nested(10)?.let {
            val settings = MeshProto.bytes(it, 2)?.let(MeshProto::fields).orEmpty()
            val key = MeshProto.bytes(settings, 2)
            val role = MeshProto.number(it, 3) ?: 0
            // proto3 omits an empty PSK: no crypto on the primary channel, while a secondary channel reuses the primary key.
            val security = when {
                (key == null || key.isEmpty()) && role == 2L -> "SAME KEY AS PRIMARY CHANNEL"
                key == null || key.isEmpty() || (key.size == 1 && key[0] == 0.toByte()) -> "UNENCRYPTED"
                key.size == 1 -> "PUBLIC / DEFAULT KEY"
                isPublicKey(key) -> "PUBLIC / DEFAULT KEY"
                key.size == 16 || key.size == 32 -> "CUSTOM KEY (not verified private)"
                else -> "UNKNOWN KEY"
            }
            return Event.Channel((MeshProto.number(it, 1) ?: 0).toInt(),
                MeshProto.bytes(settings, 3)?.let(MeshProto::text)?.take(30).orEmpty(), security, role != 0L)
        }
        nested(11)?.let { return Event.Queue(MeshProto.number(it, 4) ?: 0, MeshProto.number(it, 1) ?: 0) }
        val packet = nested(2) ?: return null
        val from = MeshProto.number(packet, 1, 5) ?: 0
        val body = MeshProto.bytes(packet, 4)?.let(MeshProto::fields) ?: return null
        val payload = MeshProto.bytes(body, 2) ?: byteArrayOf()
        return when (MeshProto.number(body, 1)) {
            1L -> Event.Text(from, MeshProto.number(packet, 6, 5) ?: 0,
                (MeshProto.number(packet, 3) ?: 0).toInt(), MeshProto.text(payload))
            3L -> position(payload)?.let { Event.Position(from, it.first, it.second) }
            5L -> Event.Ack(MeshProto.number(body, 6, 5) ?: 0,
                MeshProto.number(MeshProto.fields(payload), 3) ?: 0)
            else -> null
        }
    }

    private fun isPublicKey(key: ByteArray): Boolean {
        val base = byteArrayOf(0xd4.toByte(), 0xf1.toByte(), 0xbb.toByte(), 0x3a, 0x20, 0x29, 0x07, 0x59,
            0xf0.toByte(), 0xbc.toByte(), 0xff.toByte(), 0xab.toByte(), 0xcf.toByte(), 0x4e, 0x69)
        return key.size == 16 && key.take(15) == base.toList() && (key.last().toInt() and 255) in 1..10
    }

    private fun position(bytes: ByteArray): Pair<LatLon, Long?>? {
        val fields = MeshProto.fields(bytes)
        val lat = MeshProto.number(fields, 1, 5)?.toInt() ?: return null
        val lon = MeshProto.number(fields, 2, 5)?.toInt() ?: return null
        val at = LatLon(lat * 1e-7, lon * 1e-7)
        if (!at.isValid) throw IllegalArgumentException("Radio reported invalid coordinates")
        val time = (MeshProto.number(fields, 7, 5) ?: MeshProto.number(fields, 4, 5))?.takeIf { it > 0 }
        return at to time
    }

    fun frame(bytes: ByteArray): ByteArray {
        require(bytes.size in 1..512)
        return byteArrayOf(0x94.toByte(), 0xc3.toByte(), (bytes.size ushr 8).toByte(), bytes.size.toByte()) + bytes
    }

    fun readFrame(input: InputStream): ByteArray {
        fun next(): Int = input.read().also { if (it < 0) throw EOFException("Radio disconnected") }
        var previous = -1
        var scanned = 0
        while (true) {
            val b = next()
            if (previous == 0x94 && b == 0xc3) break
            previous = b
            require(++scanned <= 4096) { "Radio stream has no valid frame" }
        }
        val length = (next() shl 8) or next()
        require(length in 1..512) { "Invalid radio frame length: $length" }
        return ByteArray(length) { next().toByte() }
    }
}

/**
 * Radio operations waiting for the transport, one in flight at a time. Each is checked again immediately
 * before it starts, so a broadcast queued behind slower work can't go out after its confirmation stopped applying.
 * Not thread-safe: use it from one thread, the same one that applies settings received from the radio.
 */
class RadioQueue(private val limit: Int = 16) {
    class Op(val start: () -> Boolean, val valid: () -> Boolean = { true }, val dropped: () -> Unit = {})

    private val ops = ArrayDeque<Op>()
    var busy = false; private set
    val size get() = ops.size

    fun offer(op: Op): Boolean = ops.size < limit && ops.add(op)

    /** Starts the next operation that is still valid, dropping stale ones. Null when busy or empty; otherwise what [Op.start] returned. */
    fun next(): Boolean? {
        while (!busy) {
            val op = ops.removeFirstOrNull() ?: return null
            if (!op.valid()) { op.dropped(); continue }
            busy = true
            return op.start()
        }
        return null
    }

    fun finished() { busy = false }
    fun clear() { ops.clear(); busy = false }
}
