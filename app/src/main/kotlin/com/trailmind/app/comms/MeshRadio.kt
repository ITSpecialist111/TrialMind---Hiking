package com.trailmind.app.comms

import android.annotation.SuppressLint
import android.bluetooth.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.trailmind.app.TrailMindApp
import com.trailmind.core.comms.LocalAddress
import com.trailmind.core.comms.MeshProto
import com.trailmind.core.comms.RadioQueue
import com.trailmind.core.comms.MeshtasticProtocol as Protocol
import com.trailmind.core.geo.LatLon
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Foreground-only radio connection. Never changes the radio's region, keys, channels or firmware. */
@SuppressLint("MissingPermission")
class MeshRadio(private val app: TrailMindApp) {
    data class Line(val id: Long, val text: String, val outgoing: Boolean, var state: String)
    /** Bytes for the radio. [valid] is checked again on the main thread immediately before the transport receives them. */
    private class Write(val bytes: ByteArray, val valid: () -> Boolean = { true }, val dropped: () -> Unit = {})
    private val handler = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()
    private val random = SecureRandom()
    private var epoch = 0
    private var configId = 0L
    private var socket: Socket? = null
    private var gatt: BluetoothGatt? = null
    private var writePacket: ((Write) -> Boolean)? = null
    private var ownId = 0L
    private val queue = RadioQueue()
    private var bleMtu = 23
    private var poll: Runnable? = null
    private val timeout = Runnable { fail("Radio connection / operation timed out. Reconnect and check the radio.") }
    private val configTimeout = Runnable { if (!ready) fail("Radio did not complete configuration within 20 seconds.") }
    val nodes = LinkedHashMap<Long, Protocol.Node>()
    val channels = LinkedHashMap<Int, Protocol.Event.Channel>()
    val lines = ArrayList<Line>()
    var status = "NO RADIO - connect your own Meshtastic device"; private set
    var ready = false; private set
    var simulated = false; private set
    var ignored = 0; private set
    /** Changes whenever the link or a channel's settings change; a broadcast confirmation is only valid for one revision. */
    var revision = 0; private set
    private var lastSendMs = 0L

    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
    private fun changed() { listeners.toList().forEach { it() } }
    private fun id() = (random.nextInt().toLong() and 0xffffffffL).coerceAtLeast(1)

    fun disconnect(message: String = "NO RADIO - disconnected") {
        epoch++
        revision++
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(configTimeout)
        poll?.let(handler::removeCallbacks); poll = null
        writePacket = null
        queue.clear()
        socket?.let { try { it.close() } catch (e: java.io.IOException) { Log.w("MeshRadio", "Socket close failed", e) } }
        socket = null
        try { gatt?.disconnect(); gatt?.close() } catch (e: SecurityException) { Log.w("MeshRadio", "Bluetooth permission revoked", e) }
        gatt = null
        ready = false; simulated = false; ownId = 0; ignored = 0
        nodes.clear(); channels.clear(); lines.clear()
        status = message
        changed()
    }

    private fun fail(message: String) {
        Log.w("MeshRadio", message)
        disconnect(message)
    }

    private fun ignore(reason: String) {
        ignored++
        Log.w("MeshRadio", "Ignored radio packet: $reason")
        changed()
    }

    fun connectTcp(address: String) {
        val host = try { LocalAddress.parse(address) } catch (e: IllegalArgumentException) { status = e.message.orEmpty(); changed(); return }
        disconnect()
        val session = epoch
        configId = id()
        handler.postDelayed(configTimeout, 20_000)
        status = "CONNECTING - local TCP radio (unencrypted phone-to-radio link)"
        changed()
        val connection = Socket()
        socket = connection
        Thread({
            // One dedicated writer, fed one write at a time by the main-thread queue, so nothing waits behind unrelated work.
            val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "meshtastic-tcp-write").apply { isDaemon = true } }
            try {
                connection.connect(InetSocketAddress(host, 4403), 5000)
                val output = connection.getOutputStream()
                fun write(bytes: ByteArray) { synchronized(output) { output.write(Protocol.frame(bytes)); output.flush() } }
                handler.post {
                    if (session == epoch) writePacket = { w ->
                        enqueue(RadioQueue.Op({
                            try {
                                writer.execute {
                                    try { write(w.bytes); handler.post { if (session == epoch) finished() } }
                                    catch (e: java.io.IOException) { handler.post { if (session == epoch) fail("Radio write failed: ${e.message}") } }
                                }
                                true
                            } catch (e: RejectedExecutionException) { false }
                        }, w.valid, w.dropped))
                    }
                }
                write(Protocol.configure(configId))
                val input = connection.getInputStream()
                while (!connection.isClosed) {
                    val bytes = Protocol.readFrame(input)
                    handler.post { if (session == epoch) accept(bytes) }
                }
            } catch (e: Exception) {
                if (e !is java.io.IOException && e !is IllegalArgumentException && e !is SecurityException) throw e
                handler.post { if (session == epoch) fail("Radio TCP failed: ${e.message}") }
            } finally {
                writer.shutdownNow()
                try { connection.close() } catch (e: java.io.IOException) { Log.w("MeshRadio", "Socket close failed", e) }
            }
        }, "meshtastic-tcp").apply { isDaemon = true; start() }
    }

    fun connectBluetooth(address: String) {
        disconnect()
        val session = epoch
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) { fail("Bluetooth is unavailable on this device."); return }
        if (!BluetoothAdapter.checkBluetoothAddress(address)) { fail("Enter the radio's Bluetooth MAC address."); return }
        configId = id()
        handler.postDelayed(configTimeout, 20_000)
        status = "CONNECTING - Bluetooth radio; approve pairing if Android asks"
        changed()
        fun current(block: () -> Unit) { handler.post { if (session == epoch) block() } }
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, code: Int, state: Int) = current {
                if (code != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                    fail("Bluetooth radio disconnected (status $code).")
                } else if (state == BluetoothProfile.STATE_CONNECTED && !g.requestMtu(512)) {
                    fail("Could not negotiate the radio MTU.")
                }
            }
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, code: Int) = current {
                if (code != BluetoothGatt.GATT_SUCCESS || mtu < 23) fail("Radio MTU negotiation failed.")
                else {
                    bleMtu = mtu
                    if (!g.discoverServices()) fail("Could not discover Meshtastic services.")
                }
            }
            override fun onServicesDiscovered(g: BluetoothGatt, code: Int) = current {
                val service = g.getService(SERVICE)
                val to = service?.getCharacteristic(TO_RADIO)
                val from = service?.getCharacteristic(FROM_RADIO)
                val number = service?.getCharacteristic(FROM_NUM)
                val descriptor = number?.getDescriptor(CCC)
                if (code != BluetoothGatt.GATT_SUCCESS || to == null || from == null || number == null || descriptor == null) {
                    fail("Device does not expose the Meshtastic client service."); return@current
                }
                writePacket = send@{ w ->
                    val bytes = w.bytes
                    if (bytes.size > bleMtu - 3) {
                        status = "Radio packet needs ${bytes.size} bytes; negotiated BLE write limit is ${bleMtu - 3}. Shorten the message or use TCP."
                        changed()
                        return@send false
                    }
                    enqueue(RadioQueue.Op({
                    if (Build.VERSION.SDK_INT >= 33)
                        g.writeCharacteristic(to, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                    else {
                        @Suppress("DEPRECATION")
                        to.value = bytes
                        to.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        @Suppress("DEPRECATION")
                        g.writeCharacteristic(to)
                    }
                    }, w.valid, w.dropped))
                }
                enqueue {
                    if (!g.setCharacteristicNotification(number, true)) false
                    else if (Build.VERSION.SDK_INT >= 33)
                        g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    else {
                        @Suppress("DEPRECATION")
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(descriptor)
                    }
                }
                writePacket?.invoke(Write(Protocol.configure(configId)))
                poll = object : Runnable {
                    override fun run() {
                        if (session != epoch) return
                        if (!queue.busy && queue.size == 0) readMailbox()
                        handler.postDelayed(this, 1000)
                    }
                }.also { handler.postDelayed(it, 1000) }
            }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, code: Int) = current { completed(code) }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, code: Int) = current { completed(code); readMailbox() }
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, code: Int) =
                current { readResult(value, code) }
            @Deprecated("Compatibility callback for Android 12 and earlier")
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, code: Int) {
                if (Build.VERSION.SDK_INT < 33) {
                    @Suppress("DEPRECATION") val bytes = c.value?.copyOf() ?: byteArrayOf()
                    current { readResult(bytes, code) }
                }
            }
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) = current { readMailbox() }
            @Deprecated("Compatibility callback for Android 12 and earlier")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < 33) current { readMailbox() }
            }
        }
        try {
            if (!adapter.isEnabled) { fail("Turn Bluetooth on before connecting."); return }
            gatt = adapter.getRemoteDevice(address).connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) fail("Android could not open the Bluetooth connection.")
        } catch (e: SecurityException) { fail("Nearby devices permission is required: ${e.message}") }
    }

    private fun enqueue(start: () -> Boolean) = enqueue(RadioQueue.Op(start))
    private fun enqueue(op: RadioQueue.Op): Boolean {
        if (!queue.offer(op)) { fail("Radio operation queue is full."); return false }
        pump()
        return true
    }
    private fun pump() {
        if (queue.busy) return
        val started = try { queue.next() } catch (e: SecurityException) { fail("Bluetooth permission was revoked: ${e.message}"); return }
        when (started) {
            null -> {}
            false -> fail("The radio link refused an operation. Reconnect.")
            true -> { handler.removeCallbacks(timeout); handler.postDelayed(timeout, 10_000) }
        }
    }
    private fun completed(code: Int) {
        if (code != BluetoothGatt.GATT_SUCCESS) { fail("Radio Bluetooth operation failed ($code)."); return }
        finished()
    }
    private fun finished() {
        handler.removeCallbacks(timeout)
        queue.finished()
        pump()
    }
    private fun readMailbox() {
        val g = gatt ?: return
        val from = g.getService(SERVICE)?.getCharacteristic(FROM_RADIO) ?: return
        if (queue.size < 2) enqueue { g.readCharacteristic(from) }
    }
    private fun readResult(bytes: ByteArray, code: Int) {
        val session = epoch
        // Apply what the radio sent, which may be a new channel key, before the next queued write is checked.
        if (code == BluetoothGatt.GATT_SUCCESS && bytes.isNotEmpty()) accept(bytes)
        if (session != epoch) return
        completed(code)
        if (code == BluetoothGatt.GATT_SUCCESS && bytes.isNotEmpty()) readMailbox()
    }

    /** One bad packet is skipped; only broken framing or transport errors end the session. */
    private fun accept(bytes: ByteArray) {
        val event = try { Protocol.read(bytes) }
        catch (e: IllegalArgumentException) { ignore("malformed data: ${e.message}"); return }
        catch (e: java.nio.charset.CharacterCodingException) { ignore("text is not valid UTF-8"); return }
        when (event) {
            is Protocol.Event.MyNode -> ownId = event.id
            is Protocol.Event.ConfigComplete -> if (event.id == configId && ownId != 0L) {
                ready = true
                handler.removeCallbacks(configTimeout)
                status = if (simulated) "SIMULATION - no radio or RF transmission" else "RADIO READY - text and position only; not field-tested"
            }
            // Any channel push can carry a new key even when the visible label is unchanged.
            is Protocol.Event.Channel -> if (event.index in 0..7) {
                channels[event.index] = event
                revision++
            }
            is Protocol.Event.NodeInfo -> {
                if (nodes.size < 256 || nodes.containsKey(event.node.id)) nodes[event.node.id] = event.node
            }
            is Protocol.Event.Position -> {
                val previous = nodes[event.from]
                if (nodes.size < 256 || previous != null)
                    nodes[event.from] = Protocol.Node(event.from, previous?.name ?: "!${event.from.toString(16)}", event.at, event.timeS)
            }
            is Protocol.Event.Text -> {
                if (lines.none { !it.outgoing && it.id == event.id && it.text.startsWith("!${event.from.toString(16)}:") }) {
                    lines.add(Line(event.id, "!${event.from.toString(16)}: ${event.text}", false,
                        "RECEIVED ch ${event.channel}${if (simulated) " (simulated)" else ""}"))
                }
            }
            is Protocol.Event.Ack -> lines.lastOrNull { it.outgoing && it.id == event.requestId }?.state =
                if (event.error == 0L) "MESH ACK${if (simulated) " (simulated)" else ""} - not a read receipt"
                else "RADIO ERROR ${event.error}"
            is Protocol.Event.Queue -> lines.lastOrNull { it.outgoing && it.id == event.id }?.state =
                if (event.error == 0L) "QUEUED BY RADIO - not delivered" else "RADIO REJECTED ${event.error}"
            Protocol.Event.Reboot -> { fail("Radio rebooted. Reconnect before sending."); return }
            null -> {}
        }
        while (lines.size > 100) lines.removeAt(0)
        changed()
    }

    /**
     * Returns true when the packet was handed to the radio; false leaves a reason in [status].
     * [revision] is the value the user confirmed against, so a changed link or channel key is never sent under old consent.
     */
    fun send(text: String, channel: Int, revision: Int) = transmit(channel, revision, text) { id -> Protocol.sendText(text, id, channel) }
    fun sendPosition(at: LatLon, timeS: Long, channel: Int, revision: Int) =
        transmit(channel, revision, "Position shared on channel $channel") { id -> Protocol.sendPosition(at, timeS, id, channel) }

    private fun transmit(channel: Int, confirmed: Int, label: String, encode: (Long) -> ByteArray): Boolean {
        if (!ready || channels[channel]?.enabled != true || writePacket == null) { status = "No ready radio channel selected."; changed(); return false }
        if (confirmed != revision) { status = "Radio link or channel settings changed. Check the channel and confirm again."; changed(); return false }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSendMs < 5000) { status = "Wait five seconds between radio sends to limit airtime."; changed(); return false }
        val id = id()
        val packet = try { encode(id) } catch (e: IllegalArgumentException) { status = e.message.orEmpty(); changed(); return false }
        val line = Line(id, label, true, "SUBMITTED TO RADIO - awaiting acknowledgment")
        lines.add(line)
        while (lines.size > 100) lines.removeAt(0)
        val session = epoch
        // Checked again when the write reaches the front of the queue, in case settings changed while it waited.
        val write = Write(packet, valid = { session == epoch && confirmed == revision && channels[channel]?.enabled == true }) {
            if (session == epoch) {
                line.state = "NOT SENT - radio settings changed before sending; confirm again"
                status = "Radio link or channel settings changed before the queued send. Check the channel and confirm again."
                changed()
            }
        }
        // The line exists first because a simulated radio acknowledges inside the write.
        if (writePacket?.invoke(write) != true || session != epoch) { lines.remove(line); changed(); return false }
        lastSendMs = now
        handler.postDelayed({
            if (session == epoch) {
                lines.lastOrNull { it.id == id && it.outgoing && !it.state.contains("ACK") && !it.state.contains("ERROR") &&
                    !it.state.contains("REJECTED") && !it.state.startsWith("NOT SENT") }?.state = "UNCONFIRMED - no mesh acknowledgment"
                changed()
            }
        }, 60_000)
        changed()
        return true
    }

    fun simulate() {
        disconnect()
        simulated = true
        configId = id()
        lastSendMs = -5000
        writePacket = { w ->
            val envelope = MeshProto.fields(w.bytes)
            val packet = MeshProto.bytes(envelope, 1)?.let(MeshProto::fields)
            val packetId = packet?.let { MeshProto.number(it, 6, 5) }
            if (packetId != null) {
                val routing = MeshProto.Writer().number(3, 0).build()
                val data = MeshProto.Writer().number(1, 5).bytes(2, routing).fixed(6, packetId).build()
                accept(MeshProto.Writer().bytes(2, MeshProto.Writer().fixed(1, 42).bytes(4, data).build()).build())
            }
            true
        }
        accept(MeshProto.Writer().bytes(3, MeshProto.Writer().number(1, 42).build()).build())
        val settings = MeshProto.Writer().bytes(2, byteArrayOf(1)).bytes(3, "Demo".toByteArray()).build()
        accept(MeshProto.Writer().bytes(10, MeshProto.Writer().bytes(2, settings).number(3, 1).build()).build())
        accept(MeshProto.Writer().number(7, configId).build())
        val text = MeshProto.Writer().number(1, 1).bytes(2, "Simulated radio. No RF link.".toByteArray()).build()
        accept(MeshProto.Writer().bytes(2, MeshProto.Writer().fixed(1, 43).fixed(6, 10).bytes(4, text).build()).build())
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
        val TO_RADIO: UUID = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
        val FROM_RADIO: UUID = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
        val FROM_NUM: UUID = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")
        val CCC: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
