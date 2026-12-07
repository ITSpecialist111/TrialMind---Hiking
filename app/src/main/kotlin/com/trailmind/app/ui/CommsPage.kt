package com.trailmind.app.ui

import android.bluetooth.BluetoothManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import com.trailmind.app.Async
import com.trailmind.app.R
import com.trailmind.app.comms.audioDeviceLabel
import com.trailmind.core.geo.LatLon

class CommsPage(host: MainActivity) : Page(host) {
    private var state: TextView? = null
    private var messages: TextView? = null
    private var ptt: View? = null
    private val listener: () -> Unit = {
        state?.text = "${app.comms.status}\n${app.comms.audioStatus}\n" +
            "${app.comms.liveCount} live peers | ${app.comms.rejected} packets rejected | ${app.comms.dropped} audio frames dropped | ${app.comms.replayCount} replay clips"
        messages?.text = app.comms.chat.takeLast(30).reversed().joinToString("\n\n") { "${it.text}\n${it.state}" }.ifEmpty { "No messages this session" }
        ptt?.isEnabled = app.comms.connected && app.comms.liveCount > 0
    }

    override fun onShow() { app.comms.addListener(listener); listener() }
    override fun onHide() { app.comms.stopTalking(); app.comms.removeListener(listener) }

    override fun render(): View = scaffold("Field communications") {
        addView(ui.text("Phone-to-phone voice & chat", Ui.T.TITLE))
        addView(ui.text("Same Wi-Fi or a phone hotspot; no internet required. Both phones must join the same TrailMind trip group and enter each other's local IP. This is not Wi-Fi Direct, triangulation or a cloud relay.", Ui.T.CAPTION))
        addView(ui.button("Trip group", R.drawable.ic_share, Ui.B.TONAL) { host.push(GroupPage(host)) })
        addView(ui.text("This phone: ${app.comms.localAddresses()}\nUDP port 45872. Some guest Wi-Fi networks block peer traffic.", Ui.T.CAPTION))
        val peers = ui.input("Peer IPv4 addresses, comma separated")
        addView(peers)
        addView(ui.button("Connect LAN") { app.comms.join(peers.text.toString()) })
        state = ui.text("", Ui.T.CAPTION).also { addView(it) }
        addView(ui.button("Enable audio session", null, Ui.B.TONAL) {
            host.withMicrophonePermission {
                if (!app.comms.connected) { host.toast("Connect LAN first."); return@withMicrophonePermission }
                host.requestNotificationPermissionIfNeeded()
                try { app.comms.startService(host) }
                catch (e: IllegalStateException) { host.toast("Android could not start audio: ${e.message}"); return@withMicrophonePermission }
                catch (e: SecurityException) { host.toast("Audio permission unavailable: ${e.message}"); return@withMicrophonePermission }
                host.toast("Audio session requested. Choose an audio device next.")
            }
        })
        fun chooseAudio() {
            val devices = app.comms.devices()
            if (devices.isEmpty()) host.toast("No communication audio devices. Android 12 or later is required.")
            else ui.dialog().setTitle("Audio input / output").setItems(devices.map { audioDeviceLabel(it.type, it.productName) }.toTypedArray()) { _, which ->
                app.comms.listen(devices[which])
            }.setNegativeButton("Cancel", null).show()
        }
        addView(ui.button("Choose phone / headset audio", null, Ui.B.TONAL) {
            // The phone and wired headsets need no Bluetooth permission, so a refusal still offers them.
            host.withBluetoothPermission(denied = {
                host.toast("Without Nearby devices, Bluetooth headsets may be missing from the list.")
                chooseAudio()
            }) { chooseAudio() }
        })
        addView(ui.text("Listen and speak on one channel. Channel numbers here are separate from Meshtastic.", Ui.T.CAPTION))
        addView(ui.flow {
            for (value in 0..3) addView(ui.chip("Channel ${value + 1}", selected = app.comms.channel == value) {
                app.comms.setChannel(value); refresh()
            })
        })
        val talk = ui.button("Hold to talk", null) {}
        talk.contentDescription = "Hold to talk. Release, cancel or leave the page to stop."
        talk.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { view.parent.requestDisallowInterceptTouchEvent(true); app.comms.startTalking() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    app.comms.stopTalking(); view.parent.requestDisallowInterceptTouchEvent(false)
                    if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                }
            }
            true
        }
        talk.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_SPACE || key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_DPAD_CENTER) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) app.comms.startTalking()
                if (event.action == KeyEvent.ACTION_UP) app.comms.stopTalking()
                true
            } else false
        }
        ptt = talk
        addView(talk)
        addView(ui.actionRow {
            addView(ui.button("Replay last", null, Ui.B.TONAL) { app.comms.replayLast() }, ui.lp(0, weight = 1f))
            addView(ui.button("Mute audio", null, Ui.B.TONAL) { app.comms.mute() }, ui.lp(0, weight = 1f))
        })
        val text = ui.input("Message (maximum 200 UTF-8 bytes)")
        addView(text)
        addView(ui.button("Send to LAN peers", null, Ui.B.TONAL) { if (app.comms.sendText(text.text.toString())) text.text.clear() })
        messages = ui.text("", Ui.T.CAPTION).also { addView(it) }
        addView(ui.button("Disconnect & clear session", null, Ui.B.TONAL) { app.comms.leave() })
        addView(ui.text("Voice and chat use AES-GCM with a separate key derived from the trip code. Anyone with the code can impersonate a peer. Phone clocks must agree within 10 seconds. Audio is 16 kHz PCM, LAN-only, never sent over LoRa. Replay holds received audio only: up to 10 minutes / 40 clips / 8 MiB in memory, cleared on disconnect. Keep this page open for on-screen PTT; background listening needs the enabled foreground session. Headset loss mutes playback. Physical audio routing and locked-screen operation still need device tests.", Ui.T.CAPTION))
        addView(ui.button("LoRa / Meshtastic", R.drawable.ic_share, Ui.B.TONAL) { host.push(MeshRadioPage(host)) })
        listener()
    }
}

class MeshRadioPage(host: MainActivity) : Page(host) {
    private var state: TextView? = null
    private var messages: TextView? = null
    private var selected = 0
    private var channelLabel: TextView? = null
    private val listener: () -> Unit = {
        val radio = app.meshRadio
        state?.text = "${radio.status}" + (if (radio.ignored > 0) "\nIgnored ${radio.ignored} malformed radio packets" else "") + "\n" +
            radio.nodes.values.joinToString("\n") { node ->
            "${node.name}: ${node.position?.let { "${it.lat}, ${it.lon}" } ?: "no position"}" +
                (node.positionTimeS?.let { System.currentTimeMillis() / 1000 - it }?.takeIf { it >= 0 }
                    ?.let { " | fix age $it s" } ?: " | fix age unknown")
        }
        channelLabel?.text = radio.channels[selected]?.let { "Channel $selected ${it.name}: ${it.security}" } ?: "No channel configuration received"
        messages?.text = radio.lines.takeLast(30).reversed().joinToString("\n\n") { "${it.text}\n${it.state}" }.ifEmpty { "No radio messages this session" }
    }
    private val ticker = object : Runnable {
        override fun run() { listener(); Async.main.postDelayed(this, 1000) }
    }
    override fun onShow() { app.meshRadio.addListener(listener); Async.main.removeCallbacks(ticker); Async.main.post(ticker) }
    override fun onHide() { app.meshRadio.removeListener(listener); Async.main.removeCallbacks(ticker) }

    override fun render(): View = scaffold("LoRa / Meshtastic") {
        addView(ui.text("Bring your own Meshtastic radio", Ui.T.TITLE))
        addView(ui.text("Text and manually shared positions only. Phones do not contain a LoRa radio. Configure legal region, frequency and channel keys in the official Meshtastic app first, then disconnect that app. TrailMind never changes radio configuration.", Ui.T.CAPTION))
        state = ui.text("", Ui.T.CAPTION).also { addView(it) }
        val bluetooth = ui.input("Radio Bluetooth MAC address (AA:BB:CC:DD:EE:FF)")
        addView(bluetooth)
        val radioDenied = { host.toast("TrailMind needs the Nearby devices permission to reach a Bluetooth radio.") }
        addView(ui.button("Choose paired Bluetooth radio", null, Ui.B.TONAL) {
            host.withBluetoothPermission(radioDenied) {
                try {
                    val devices = host.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty().toList()
                    if (devices.isEmpty()) host.toast("Pair the radio using Android settings or Meshtastic first, or enter its address.")
                    else ui.dialog().setTitle("Paired devices").setItems(devices.map { it.name ?: it.address }.toTypedArray()) { _, i ->
                        bluetooth.setText(devices[i].address)
                    }.setNegativeButton("Cancel", null).show()
                } catch (e: SecurityException) { host.toast("Nearby devices permission is required.") }
            }
        })
        addView(ui.button("Connect Bluetooth radio") {
            host.withBluetoothPermission(radioDenied) { app.meshRadio.connectBluetooth(bluetooth.text.toString().trim().uppercase()) }
        })
        val address = ui.input("Radio local IPv4 (TCP 4403)")
        addView(address)
        addView(ui.button("Connect local TCP radio", null, Ui.B.TONAL) {
            ui.confirm("Unencrypted local radio API", "Use only a trusted LAN. The phone-to-radio TCP connection includes channel configuration and readable messages. It is not protected by LoRa channel encryption.", "Connect") {
                app.meshRadio.connectTcp(address.text.toString())
            }
        })
        addView(ui.button("Run isolated radio simulation", null, Ui.B.TONAL) {
            ui.confirm("Simulation only", "Disconnects real radio links. Uses fabricated protocol responses in memory; no RF, no location sharing and no map contacts.", "Simulate") { app.meshRadio.simulate() }
        })
        channelLabel = ui.text("", Ui.T.CAPTION).also { addView(it) }
        addView(ui.button("Choose configured channel", null, Ui.B.TONAL) {
            val channels = app.meshRadio.channels.values.filter { it.enabled }
            if (channels.isEmpty()) host.toast("Connect and wait for radio configuration.")
            else ui.dialog().setTitle("Broadcast channel").setItems(channels.map { "${it.index}: ${it.name} - ${it.security}" }.toTypedArray()) { _, i ->
                selected = channels[i].index; listener()
            }.setNegativeButton("Cancel", null).show()
        })
        val text = ui.input("Radio text (maximum 200 UTF-8 bytes)")
        addView(text)
        addView(ui.button("Broadcast text on radio", null, Ui.B.TONAL) {
            confirmShare { channel, revision -> if (app.meshRadio.send(text.text.toString(), channel, revision)) text.text.clear() }
        })
        addView(ui.button("Share current position once", null, Ui.B.TONAL) {
            if (app.meshRadio.simulated) { host.toast("Simulation does not share your position."); return@button }
            host.withLocationPermission {
                val fix = app.location.latest
                if (fix == null || System.currentTimeMillis() - fix.location.time !in 0..60_000) {
                    host.toast("A GPS fix no older than one minute is required."); return@withLocationPermission
                }
                confirmShare { channel, revision ->
                    if (System.currentTimeMillis() - fix.location.time !in 0..60_000) host.toast("Position expired. Request a fresh fix.")
                    else app.meshRadio.sendPosition(LatLon(fix.lat, fix.lon), fix.location.time / 1000, channel, revision)
                }
            }
        })
        messages = ui.text("", Ui.T.CAPTION).also { addView(it) }
        addView(ui.button("Show radio contact on map", null, Ui.B.TONAL) {
            val nodes = app.meshRadio.nodes.values.filter { it.position != null }
            if (nodes.isEmpty() || app.meshRadio.simulated) host.toast("No real radio positions available.")
            else ui.dialog().setTitle("Last known radio positions").setItems(nodes.map { it.name }.toTypedArray()) { _, i ->
                nodes[i].position?.let { host.map.centerOn(it, 14.0); host.showTab(MainActivity.Tab.MAP) }
            }.setNegativeButton("Cancel", null).show()
        })
        addView(ui.button("Disconnect radio & clear session", null, Ui.B.TONAL) { app.meshRadio.disconnect() })
        addView(ui.text("Connections run only while TrailMind is visible. Radio contact positions are shown on the 2D map, labelled by fix age; unknown age is not live. DEFAULT/PUBLIC keys are not private. A custom key is not proof of secrecy; gateways may forward messages. MESH ACK is not a read receipt or emergency dispatch. Bluetooth, RF range and radio interoperability need physical-device testing. No voice, TAK objects, files or automatic SOS forwarding over this link.", Ui.T.CAPTION))
        listener()
    }

    /** The send uses the channel and radio revision shown in this dialog; MeshRadio refuses it if either changed. */
    private fun confirmShare(send: (channel: Int, revision: Int) -> Unit) {
        val index = selected
        val revision = app.meshRadio.revision
        val channel = app.meshRadio.channels[index]
        if (!app.meshRadio.ready || channel?.enabled != true) { host.toast("No ready radio channel."); return }
        ui.confirm(if (app.meshRadio.simulated) "Simulated broadcast" else "Broadcast to channel $index",
            "${channel.security}. Everyone on this channel may read this, and gateways may forward it. Not a private direct message.", "Send") {
            send(index, revision)
        }
    }
}
