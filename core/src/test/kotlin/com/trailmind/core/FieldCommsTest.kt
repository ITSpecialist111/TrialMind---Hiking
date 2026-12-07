package com.trailmind.core

import com.trailmind.core.comms.*
import com.trailmind.core.frontier.group.GroupCode
import com.trailmind.core.geo.LatLon
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import kotlin.test.*

class FieldCommsTest {
    @Test fun oldCaptureCannotSendAfterReleaseOrWhenANewPressStarts() {
        val gate = PttGate()
        val first = gate.begin()
        var sends = 0
        assertTrue(gate.transmit(first) { sends++ })
        val captured = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val oldWorker = Thread {
            captured.countDown()
            check(resume.await(3, TimeUnit.SECONDS))
            gate.transmit(first) { sends++ }
        }.apply { start() }
        assertTrue(captured.await(3, TimeUnit.SECONDS))
        gate.end()
        val second = gate.begin()
        resume.countDown()
        oldWorker.join(3000)
        assertFalse(oldWorker.isAlive)
        assertEquals(1, sends)
        assertTrue(gate.transmit(second) { sends++ })
        gate.end()
        assertFalse(gate.transmit(second) { sends++ })
        assertEquals(2, sends)
    }

    @Test fun encryptedVoiceRejectsWrongKeysTamperingDuplicatesAndExpiredPackets() {
        val code = GroupCode.generate()
        val tx = CommsCipher(code)
        val rx = CommsCipher(code)
        val message = CommsCipher.Message(CommsCipher.Kind.AUDIO, 2, 123, ByteArray(640) { (it % 100).toByte() })
        val bytes = tx.seal(message, 50_000)
        assertNull(CommsCipher(GroupCode.generate()).open(bytes, 50_000))
        assertNull(rx.open(bytes.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }, 50_000))
        val decoded = assertNotNull(rx.open(bytes, 50_000))
        assertContentEquals(message.payload, decoded.payload)
        assertEquals(2, decoded.channel)
        assertNull(rx.open(bytes, 50_000))
        assertNull(CommsCipher(code).open(bytes, 60_001))
        assertNull(CommsCipher(code).open(bytes, 39_999))
        assertNull(rx.open(byteArrayOf(1, 2), 50_000))
        assertNull(rx.open(tx.seal(message.copy(payload = ByteArray(639)), 50_000), 50_000))
    }

    @Test fun twoRealUdpEndpointsExchangeAuthenticatedPcmAndChatBothWays() {
        fun port() = DatagramSocket(0).use { it.localPort }
        val a = InetSocketAddress("127.0.0.1", port())
        var b = InetSocketAddress("127.0.0.1", port())
        while (b.port == a.port) b = InetSocketAddress("127.0.0.1", port())
        val first = LinkedBlockingQueue<CommsCipher.Message>()
        val second = LinkedBlockingQueue<CommsCipher.Message>()
        val failures = LinkedBlockingQueue<String>()
        val code = GroupCode.generate()
        LanLink(code, setOf(b), a, { _, m -> if (m.kind != CommsCipher.Kind.HELLO) first.add(m) }, failures::add).use { left ->
            LanLink(code, setOf(a), b, { _, m -> if (m.kind != CommsCipher.Kind.HELLO) second.add(m) }, failures::add).use { right ->
                val voice = ByteArray(640) { it.toByte() }
                left.send(CommsCipher.Message(CommsCipher.Kind.AUDIO, 0, 1, voice))
                assertContentEquals(voice, assertNotNull(second.poll(5, TimeUnit.SECONDS)).payload)
                right.send(CommsCipher.Message(CommsCipher.Kind.AUDIO, 0, 2, voice.reversedArray()))
                assertContentEquals(voice.reversedArray(), assertNotNull(first.poll(5, TimeUnit.SECONDS)).payload)
                left.send(CommsCipher.Message(CommsCipher.Kind.TEXT, 1, 3, "Trail junction".toByteArray()))
                assertEquals("Trail junction", assertNotNull(second.poll(5, TimeUnit.SECONDS)).payload.toString(Charsets.UTF_8))
                right.send(CommsCipher.Message(CommsCipher.Kind.ACK, 1, 3, byteArrayOf()))
                assertEquals(CommsCipher.Kind.ACK, assertNotNull(first.poll(5, TimeUnit.SECONDS)).kind)
                assertTrue(left.livePeers().contains(b))
                assertTrue(right.livePeers().contains(a))
                assertTrue(failures.isEmpty(), failures.toString())
            }
        }
    }

    @Test fun replayIsBoundedByAgeCountAndMemoryAndClearedOnLeaving() {
        val replay = VoiceReplay()
        repeat(50) { replay.add(VoiceReplay.Clip("peer", it * 1000L, ByteArray(640))) }
        assertEquals(40, replay.list(49_000).size)
        assertTrue(replay.list(650_001).isEmpty())
        repeat(12) { replay.add(VoiceReplay.Clip("peer", 700_000, ByteArray(960_000))) }
        assertTrue(replay.list(700_000).sumOf { it.pcm.size } <= 8 * 1024 * 1024)
        replay.clear()
        assertTrue(replay.list(700_000).isEmpty())
    }

    @Test fun expiredReplayAudioIsWipedWithoutBeingRead() {
        val replay = VoiceReplay()
        replay.add(VoiceReplay.Clip("peer", 0, ByteArray(640) { 7 }))
        val held = replay.list(0).single().pcm
        replay.expire(599_999)
        assertTrue(held.all { it == 7.toByte() })
        replay.expire(600_001)
        assertTrue(held.all { it == 0.toByte() })
    }

    @Test fun meshtasticTextUsesDocumentedWireFieldsAndUtf8Budget() {
        assertContentEquals(byteArrayOf(0x0a, 0x18, 0x15, -1, -1, -1, -1, 0x18, 0, 0x22, 6, 8, 1,
            0x12, 2, 0x68, 0x69, 0x35, 4, 3, 2, 1, 0x48, 3, 0x50, 1),
            MeshtasticProtocol.sendText("hi", 0x01020304, 0))
        MeshtasticProtocol.sendText("\u00e9".repeat(100), 1, 7)
        assertFailsWith<IllegalArgumentException> { MeshtasticProtocol.sendText("\u00e9".repeat(101), 1, 0) }
        assertFailsWith<IllegalArgumentException> { MeshtasticProtocol.sendText(" ", 1, 0) }
        assertFailsWith<IllegalArgumentException> { MeshtasticProtocol.sendText("hi", 1, 8) }
    }

    @Test fun radioReadAcceptsKnownFixturesAndSignedCoordinatesButNotCorruption() {
        assertEquals(MeshtasticProtocol.Event.ConfigComplete(123), MeshtasticProtocol.read(byteArrayOf(0x38, 0x7b)))
        assertEquals(MeshtasticProtocol.Event.MyNode(42), MeshtasticProtocol.read(byteArrayOf(0x1a, 2, 8, 42)))
        val sent = MeshtasticProtocol.sendPosition(LatLon(51.5, -2.25), 123456, 25, 0)
        val packet = MeshProto.bytes(MeshProto.fields(sent), 1)!!
        val received = MeshtasticProtocol.read(MeshProto.Writer().bytes(2, MeshProto.Writer().fixed(1, 42).build() + packet).build())
        assertIs<MeshtasticProtocol.Event.Position>(received)
        assertEquals(51.5, received.at.lat, 1e-7)
        assertEquals(-2.25, received.at.lon, 1e-7)
        assertEquals(123456, received.timeS)
        for (invalid in listOf(byteArrayOf(0x12, 127), byteArrayOf(0), ByteArray(12) { 0x80.toByte() })) {
            assertFailsWith<IllegalArgumentException> { MeshtasticProtocol.read(invalid) }
        }
        assertFailsWith<IllegalArgumentException> { MeshtasticProtocol.sendPosition(LatLon(91.0, 0.0), 1, 1, 0) }
    }

    @Test fun radioFramingHandlesDebugPrefixAndRejectsOversizeOrTruncatedInput() {
        val content = byteArrayOf(0x38, 0x7b)
        assertContentEquals(content, MeshtasticProtocol.readFrame(ByteArrayInputStream("debug\n".toByteArray() + MeshtasticProtocol.frame(content))))
        assertFailsWith<IllegalArgumentException> {
            MeshtasticProtocol.readFrame(ByteArrayInputStream(byteArrayOf(0x94.toByte(), 0xc3.toByte(), 3, 0)))
        }
        assertFailsWith<EOFException> {
            MeshtasticProtocol.readFrame(ByteArrayInputStream(byteArrayOf(0x94.toByte(), 0xc3.toByte(), 0, 2, 1)))
        }
    }

    @Test fun defaultRadioKeysAreNeverLabelledPrivateAndErrorsAreNotReceipts() {
        fun channel(key: ByteArray?, role: Long = 1): MeshtasticProtocol.Event.Channel {
            val settings = MeshProto.Writer().apply { if (key != null) bytes(2, key) }.bytes(3, "Trail".toByteArray()).build()
            return MeshtasticProtocol.read(MeshProto.Writer().bytes(10,
                MeshProto.Writer().bytes(2, settings).number(3, role).build()).build()) as MeshtasticProtocol.Event.Channel
        }
        assertEquals("UNENCRYPTED", channel(byteArrayOf()).security)
        // Radios omit an empty PSK on the wire; on the primary channel that means no encryption at all.
        assertEquals("UNENCRYPTED", channel(null).security)
        assertEquals("SAME KEY AS PRIMARY CHANNEL", channel(null, role = 2).security)
        assertEquals("UNENCRYPTED", channel(byteArrayOf(0), role = 2).security)
        assertEquals("PUBLIC / DEFAULT KEY", channel(byteArrayOf(1)).security)
        val default = "d4f1bb3a20290759f0bcffabcf4e6901".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals("PUBLIC / DEFAULT KEY", channel(default).security)
        assertTrue(channel(ByteArray(32) { 31 }).security.contains("not verified"))
        val routing = MeshProto.Writer().number(3, 9).build()
        val data = MeshProto.Writer().number(1, 5).bytes(2, routing).fixed(6, 99).build()
        val event = MeshtasticProtocol.read(MeshProto.Writer().bytes(2, MeshProto.Writer().bytes(4, data).build()).build())
        assertEquals(MeshtasticProtocol.Event.Ack(99, 9), event)
    }

    @Test fun publicRadioEndpointsAndInvalidAddressesAreRejected() {
        assertEquals("192.168.1.2", LocalAddress.parse("192.168.1.2").hostAddress)
        for (bad in listOf("8.8.8.8", "example.com", "0.0.0.0", "224.1.1.1", "192.168.1.255", "10.1.2.999", "1.2.3")) {
            assertFailsWith<IllegalArgumentException> { LocalAddress.parse(bad) }
        }
    }

    @Test fun lanPeerCannotBeThisPhone() {
        val own = setOf(java.net.InetAddress.getByName("192.168.43.1"))
        assertEquals("192.168.43.20", LocalAddress.peer("192.168.43.20", own).hostAddress)
        for (self in listOf("192.168.43.1", "127.0.0.1", "127.1.2.3")) {
            assertFailsWith<IllegalArgumentException> { LocalAddress.peer(self, own) }
        }
    }

    @Test fun queuedRadioWriteIsDroppedWhenItsConfirmationGoesStaleWhileWaiting() {
        val queue = RadioQueue(limit = 3)
        val started = ArrayList<String>()
        val dropped = ArrayList<String>()
        var revision = 7
        val confirmed = revision
        fun op(name: String, valid: () -> Boolean = { true }) =
            RadioQueue.Op({ started += name; true }, valid) { dropped += name }

        assertTrue(queue.offer(op("slow mailbox read")))
        assertEquals(true, queue.next())
        assertTrue(queue.offer(op("broadcast") { revision == confirmed }))
        assertTrue(queue.offer(op("next read")))
        assertNull(queue.next(), "nothing starts while an operation is in flight")
        revision++ // a new channel key arrives before the in-flight read completes
        queue.finished()
        assertEquals(true, queue.next())
        assertEquals(listOf("slow mailbox read", "next read"), started)
        assertEquals(listOf("broadcast"), dropped)

        queue.finished()
        assertTrue(queue.offer(op("fresh broadcast") { revision == 8 }))
        assertEquals(true, queue.next())
        assertEquals("fresh broadcast", started.last())
        repeat(3) { assertTrue(queue.offer(op("fill $it"))) }
        assertFalse(queue.offer(op("overflow")), "a full queue refuses instead of growing")
        queue.clear()
        assertFalse(queue.busy)
        assertEquals(0, queue.size)
    }
}
