package com.trailmind.core.comms

import com.trailmind.core.frontier.group.GroupCode
import com.trailmind.core.frontier.group.Hkdf
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object LocalAddress {
    /** Numeric local IPv4 only: never send plaintext radio API traffic to a public host. */
    fun parse(text: String): InetAddress {
        val parts = text.trim().split(".")
        require(parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) &&
            it.toInt() in 0..255 }) { "Enter a local IPv4 address, for example 192.168.1.20" }
        val address = InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
        require((address.isSiteLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress) &&
            !address.isAnyLocalAddress && !address.isMulticastAddress && parts.last().toInt() != 255) {
            "Only local network addresses are allowed"
        }
        return address
    }

    /** A LAN voice peer: a local address that is not this phone, whose own heartbeats would otherwise count as a live peer. */
    fun peer(text: String, own: Set<InetAddress>): InetAddress {
        val address = parse(text)
        require(!address.isLoopbackAddress && address !in own) { "${address.hostAddress} is this phone. Enter the other phone's address." }
        return address
    }
}

class CommsCipher(code: GroupCode, private val random: SecureRandom = SecureRandom()) {
    enum class Kind { HELLO, AUDIO, TEXT, ACK, END }
    data class Message(val kind: Kind, val channel: Int, val id: Long, val payload: ByteArray)
    private val key = SecretKeySpec(Hkdf.expand(Hkdf.extract("TrailMind LAN v1".toByteArray(), code.bytes),
        "voice-and-chat".toByteArray(), 32), "AES")
    private val seen = LinkedHashMap<String, Long>()

    fun seal(message: Message, nowMs: Long = System.currentTimeMillis()): ByteArray {
        require(message.channel in 0..3 && message.payload.size <= 800)
        val nonce = ByteArray(12).also(random::nextBytes)
        val plain = ByteBuffer.allocate(18 + message.payload.size).put(message.kind.ordinal.toByte())
            .put(message.channel.toByte()).putLong(nowMs).putLong(message.id).put(message.payload).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(byteArrayOf(1))
        return byteArrayOf(1) + nonce + cipher.doFinal(plain)
    }

    /** Rejects unauthenticated, stale and duplicate packets before any playback or acknowledgment. */
    @Synchronized fun open(bytes: ByteArray, nowMs: Long = System.currentTimeMillis()): Message? {
        if (bytes.size !in 47..847 || bytes[0] != 1.toByte()) return null
        val nonce = bytes.copyOfRange(1, 13)
        val plain = try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
                updateAAD(byteArrayOf(1))
                doFinal(bytes, 13, bytes.size - 13)
            }
        } catch (_: GeneralSecurityException) { return null }
        val buffer = ByteBuffer.wrap(plain)
        val kind = CommsCipher.Kind.entries.getOrNull(buffer.get().toInt()) ?: return null
        val channel = buffer.get().toInt()
        val time = buffer.long
        val id = buffer.long
        if (channel !in 0..3 || time !in (nowMs - 10_000)..(nowMs + 10_000)) return null
        seen.entries.removeAll { it.value < nowMs - 10_000 }
        val token = nonce.joinToString("") { "%02x".format(it) }
        if (seen.containsKey(token) || seen.size >= 8192) return null
        seen[token] = time
        val payload = ByteArray(buffer.remaining()).also(buffer::get)
        if (kind == Kind.AUDIO && (payload.size != 640)) return null
        if (kind == Kind.TEXT && (payload.isEmpty() || payload.size > 200)) return null
        if (kind in listOf(Kind.HELLO, Kind.ACK, Kind.END) && payload.isNotEmpty()) return null
        return Message(kind, channel, id, payload)
    }
}

/** Unicast to explicitly chosen peers on a LAN/hotspot; not Wi-Fi Direct, an internet relay or Wi-Fi ranging. */
class LanLink(
    code: GroupCode,
    private val peers: Set<InetSocketAddress>,
    bind: InetSocketAddress = InetSocketAddress(PORT),
    private val receive: (InetSocketAddress, CommsCipher.Message) -> Unit,
    private val failure: (String) -> Unit,
) : Closeable {
    private val cipher = CommsCipher(code)
    private val socket = DatagramSocket(bind.also { require(peers.size in 1..4) }).apply { soTimeout = 500 }
    val localPort get() = socket.localPort
    private val heard = ConcurrentHashMap<InetSocketAddress, Long>()
    @Volatile private var running = true
    @Volatile var rejected = 0L; private set
    private val worker: Thread

    init {
        worker = Thread({
            val bytes = ByteArray(1200)
            var helloAt = 0L
            while (running) {
                try {
                    val now = System.nanoTime()
                    if (now - helloAt >= 2_000_000_000L) {
                        send(CommsCipher.Message(CommsCipher.Kind.HELLO, 0, 0, byteArrayOf()))
                        helloAt = now
                    }
                    val packet = DatagramPacket(bytes, bytes.size)
                    socket.receive(packet)
                    val peer = InetSocketAddress(packet.address, packet.port)
                    if (peer !in peers) { rejected++; continue }
                    val message = cipher.open(bytes.copyOf(packet.length))
                    if (message == null) { rejected++; continue }
                    heard[peer] = System.nanoTime()
                    receive(peer, message)
                } catch (_: SocketTimeoutException) {
                    // Timeouts drive heartbeats and allow a quiet socket to close promptly.
                } catch (e: java.io.IOException) {
                    if (running) { failure("LAN link failed: ${e.message}"); running = false; socket.close() }
                }
            }
        }, "trailmind-lan").apply { isDaemon = true; start() }
    }

    fun livePeers(): Set<InetSocketAddress> {
        val now = System.nanoTime()
        return heard.filterValues { now - it in 0..6_000_000_000L }.keys
    }

    fun send(message: CommsCipher.Message, destination: InetSocketAddress? = null) {
        check(running) { "LAN link is closed" }
        val bytes = cipher.seal(message)
        val recipients = if (destination == null) peers else setOf(destination).also { require(destination in peers) }
        for (peer in recipients) socket.send(DatagramPacket(bytes, bytes.size, peer))
    }

    override fun close() {
        running = false
        socket.close()
        heard.clear()
        if (Thread.currentThread() != worker) worker.join(1500)
    }

    companion object { const val PORT = 45872 }
}

class VoiceReplay {
    data class Clip(val sender: String, val atMs: Long, val pcm: ByteArray)
    private val clips = ArrayDeque<Clip>()
    @Synchronized fun add(clip: Clip) {
        require(clip.pcm.size <= 960_000)
        clips.addLast(clip.copy(pcm = clip.pcm.copyOf()))
        prune(clip.atMs)
    }

    @Synchronized fun list(nowMs: Long): List<Clip> { prune(nowMs); return clips.toList() }
    /** Wipes clips past the ten-minute limit even when nothing reads the replay. */
    @Synchronized fun expire(nowMs: Long) = prune(nowMs)
    @Synchronized fun clear() { clips.forEach { it.pcm.fill(0) }; clips.clear() }
    private fun prune(nowMs: Long) {
        while (clips.isNotEmpty() && (clips.first().atMs < nowMs - 600_000 || clips.size > 40 ||
                clips.sumOf { it.pcm.size } > 8 * 1024 * 1024)) clips.removeFirst().pcm.fill(0)
    }
}

/** Ending a press invalidates even a capture worker paused immediately before its next send. */
class PttGate {
    private var generation = 0L
    private var open = false
    @Synchronized fun begin(): Long { open = true; return ++generation }
    @Synchronized fun end() { open = false; generation++ }
    @Synchronized fun active(token: Long) = open && token == generation
    @Synchronized fun transmit(token: Long, send: () -> Unit): Boolean {
        if (!active(token)) return false
        send()
        return true
    }
}
