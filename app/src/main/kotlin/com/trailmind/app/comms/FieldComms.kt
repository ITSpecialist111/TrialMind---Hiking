package com.trailmind.app.comms

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.trailmind.app.Async
import com.trailmind.app.R
import com.trailmind.app.TrailMindApp
import com.trailmind.app.ui.MainActivity
import com.trailmind.core.comms.*
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Readable name for a communication device; built-in and wired devices report the phone model as their product name. */
@SuppressLint("InlinedApi")
fun audioDeviceLabel(type: Int, productName: CharSequence?): String {
    val kind = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> return "Phone earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> return "Phone speaker"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> return "Wired headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> return "Wired headphones"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth headset"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE speaker"
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio"
        AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing aid"
        else -> "Audio device (type $type)"
    }
    val name = productName?.toString()?.trim().orEmpty()
    return if (name.isEmpty()) kind else "$kind - $name"
}

/** Explicit LAN session, bounded PCM PTT and memory-only replay. No microphone is opened for listening. */
@SuppressLint("MissingPermission")
class FieldComms(private val app: TrailMindApp) {
    data class Chat(val id: Long, val text: String, var state: String)
    private val handler = Handler(Looper.getMainLooper())
    private val audio = app.getSystemService(AudioManager::class.java)
    private val listeners = LinkedHashSet<() -> Unit>()
    private var generation = 0
    @Volatile private var captureGeneration = 0
    @Volatile private var playbackGeneration = 0
    private val captureGate = PttGate()
    private val audioLock = Any()
    private data class AudioFrame(val bytes: ByteArray, val epoch: Int)
    private var outputEpoch = 0
    @Volatile private var link: LanLink? = null
    private var groupId: String? = null
    private var output: AudioTrack? = null
    private var input: AudioRecord? = null
    private var audioThread: Thread? = null
    private var recordThread: Thread? = null
    @Volatile private var playing = false
    @Volatile var talking = false; private set
    @Volatile var channel = 0; private set
    private var deviceId: Int? = null
    private var focus: AudioFocusRequest? = null
    private var previousMode = AudioManager.MODE_NORMAL
    private var modeOwned = false
    private val samples = ArrayBlockingQueue<AudioFrame>(25)
    private var droppedAudio = 0L
    private val random = SecureRandom()
    private val replay = VoiceReplay()
    private val incoming = LinkedHashMap<String, ByteArrayOutputStream>()
    private val incomingAt = HashMap<String, Long>()
    private var replaying: ByteArray? = null
    private var replayOffset = 0
    private var replayTask: Runnable? = null
    private var replayQueued = false
    val chat = ArrayList<Chat>()
    var status = "OFF - join a trip group, then connect phones on the same Wi-Fi / hotspot"; private set
    var audioStatus = "MUTED - choose an audio device"; private set
    var serviceActive = false
    /** startForegroundService calls not yet delivered; the service must reach startForeground before anything stops it. */
    private var pendingServiceStarts = 0
    private var serviceGeneration = -1
    /** True while an active or requested audio session should keep the LAN link open when the screen goes off. */
    val serviceKeepsSession get() = serviceActive || pendingServiceStarts > 0
    val connected get() = link != null
    val liveCount get() = link?.livePeers()?.size ?: 0
    val rejected get() = link?.rejected ?: 0
    val replayCount get() = replay.list(System.currentTimeMillis()).size
    val dropped get() = droppedAudio
    private var joining = false
    private var opening = false
    private val groupChanged: () -> Unit = {
        if ((connected || joining) && app.group.group?.id != groupId) leave("OFF - trip group changed or ended")
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!connected) return
            if (liveCount == 0) stopTalking()
            replay.expire(System.currentTimeMillis())
            val now = SystemClock.elapsedRealtime()
            incomingAt.filterValues { now - it >= 800 }.keys.toList().forEach(::finishClip)
            changed()
            handler.postDelayed(this, 1000)
        }
    }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(devices: Array<out AudioDeviceInfo>) {
            if (devices.any { it.id == deviceId }) mute("Audio device disconnected - select a device to resume")
        }
    }

    init { app.group.addListener(groupChanged); audio.registerAudioDeviceCallback(deviceCallback, handler) }
    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
    private fun changed() { listeners.toList().forEach { it() } }

    fun localAddresses(): String = try {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filter { it is java.net.Inet4Address && it.isSiteLocalAddress }.joinToString { it.hostAddress.orEmpty() }
            .ifEmpty { "No local IPv4 address" }
    } catch (e: java.net.SocketException) { "Could not read local addresses: ${e.message}" }

    private fun ownAddresses(): Set<java.net.InetAddress> = try {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.toSet()
    } catch (e: java.net.SocketException) { Log.w("FieldComms", "Could not read local addresses", e); emptySet() }

    fun join(addresses: String) {
        val group = app.group.group ?: run { status = "Create or join a trip group first."; changed(); return }
        // A second socket on the same port would fail while the previous attempt still holds it.
        if (opening) { status = "CONNECTING - wait for the current LAN attempt to finish"; changed(); return }
        val peers = try {
            val own = ownAddresses()
            addresses.split(",").filter { it.isNotBlank() }.map { InetSocketAddress(LocalAddress.peer(it, own), LanLink.PORT) }.toSet()
                .also { require(it.size in 1..4) { "Enter 1 to 4 peer addresses, separated by commas" } }
        } catch (e: IllegalArgumentException) { status = e.message.orEmpty(); changed(); return }
        leave()
        groupId = group.id
        joining = true
        opening = true
        val job = generation
        status = "CONNECTING - waiting for authenticated peers"
        changed()
        Async.run({
            LanLink(group.code, peers, receive = { peer, message -> handler.post {
                if (job == generation) receive(peer, message)
            } }, failure = { message -> handler.post { if (job == generation) leave(message) } })
        }) { result ->
            opening = false
            if (job != generation) { result.getOrNull()?.close(); return@run }
            joining = false
            result.onSuccess {
                link = it
                status = "LAN OPEN - peer must enter this phone's IP and the same group code"
                handler.post(ticker)
            }.onFailure { status = "Could not open LAN: ${it.message}" }
            changed()
        }
    }

    fun leave(reason: String = "OFF - session ended; replay and chat cleared") {
        generation++
        joining = false
        stopTalking()
        mute()
        link?.close(); link = null
        handler.removeCallbacks(ticker)
        replay.clear(); incoming.clear(); incomingAt.clear(); chat.clear()
        status = reason
        groupId = null
        serviceActive = false
        // Stopping a service that has not yet called startForeground crashes the app; a pending start stops itself.
        if (pendingServiceStarts == 0) app.stopService(Intent(app, CommsService::class.java))
        changed()
    }

    /** Asks Android for the playback foreground service that keeps this session listening with the screen off. */
    fun startService(context: android.content.Context) {
        pendingServiceStarts++
        serviceGeneration = generation
        try { context.startForegroundService(Intent(context, CommsService::class.java)) }
        catch (e: RuntimeException) { pendingServiceStarts--; throw e }
    }

    /** Called by [CommsService] once it is in the foreground; returns false when the requesting session has ended. */
    internal fun serviceStarted(): Boolean {
        pendingServiceStarts = (pendingServiceStarts - 1).coerceAtLeast(0)
        serviceActive = connected && serviceGeneration == generation
        changed()
        return serviceActive
    }

    internal fun serviceFailed(reason: String) {
        pendingServiceStarts = (pendingServiceStarts - 1).coerceAtLeast(0)
        leave(reason)
    }

    fun setChannel(value: Int) {
        require(value in 0..3)
        stopTalking(); cancelReplay(flush = true)
        incoming.keys.toList().forEach(::finishClip)
        channel = value
        changed()
    }

    /** Returns true when the message was sent to live peers; false leaves a reason in [status]. */
    fun sendText(text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (text.isBlank() || bytes.size > 200) { status = "Text must be 1-200 UTF-8 bytes."; changed(); return false }
        if (liveCount == 0) { status = "NO PEER - no authenticated heartbeat within six seconds."; changed(); return false }
        val id = random.nextLong()
        val line = Chat(id, text, "SENT - no receipt yet")
        chat.add(line)
        send(CommsCipher.Message(CommsCipher.Kind.TEXT, channel, id, bytes))
        trimChat()
        val job = generation
        handler.postDelayed({
            if (job == generation && line.state.startsWith("SENT")) { line.state = "UNCONFIRMED - no receipt"; changed() }
        }, 10_000)
        changed()
        return true
    }

    private fun send(message: CommsCipher.Message, to: InetSocketAddress? = null) {
        val session = link ?: return
        val job = generation
        Async.io {
            try { session.send(message, to) }
            catch (e: java.io.IOException) { handler.post { if (job == generation) leave("LAN send failed: ${e.message}") } }
            catch (e: IllegalStateException) { handler.post { if (job == generation) leave("LAN session closed: ${e.message}") } }
        }
    }

    private fun receive(peer: InetSocketAddress, message: CommsCipher.Message) {
        val from = peer.address.hostAddress.orEmpty()
        when (message.kind) {
            CommsCipher.Kind.HELLO -> {}
            CommsCipher.Kind.TEXT -> {
                val text = try { MeshProto.text(message.payload) }
                catch (_: java.nio.charset.CharacterCodingException) { status = "Rejected invalid UTF-8 chat"; changed(); return }
                chat.add(Chat(message.id, "$from [ch ${message.channel + 1}]: $text", "RECEIVED"))
                trimChat()
                send(CommsCipher.Message(CommsCipher.Kind.ACK, message.channel, message.id, byteArrayOf()), peer)
                changed()
            }
            CommsCipher.Kind.ACK -> { chat.lastOrNull { it.id == message.id && !it.state.startsWith("RECEIVED") }?.state = "RECEIVED BY $from - not read"; changed() }
            CommsCipher.Kind.AUDIO -> if (message.channel == channel && playing && !talking) {
                if (!routeValid()) { mute("Audio route changed - explicitly select an output again"); return }
                if (replayQueued) cancelReplay(flush = true)
                if (!queueAudio(message.payload)) { droppedAudio++; samples.poll(); queueAudio(message.payload) }
                val buffer = incoming.getOrPut(from) { ByteArrayOutputStream() }
                if (buffer.size() + message.payload.size <= 960_000) buffer.write(message.payload)
                incomingAt[from] = SystemClock.elapsedRealtime()
            }
            CommsCipher.Kind.END -> finishClip(from)
        }
    }
    private fun trimChat() { while (chat.size > 100) chat.removeAt(0) }
    private fun finishClip(from: String) {
        val bytes = incoming.remove(from)?.toByteArray()
        incomingAt.remove(from)
        if (bytes != null && bytes.isNotEmpty()) replay.add(VoiceReplay.Clip(from, System.currentTimeMillis(), bytes))
    }

    fun devices(): List<AudioDeviceInfo> = if (Build.VERSION.SDK_INT >= 31) audio.availableCommunicationDevices else emptyList()

    fun listen(device: AudioDeviceInfo) {
        if (Build.VERSION.SDK_INT < 31) { audioStatus = "Headset-aware PTT requires Android 12 or later."; changed(); return }
        if (!connected || !serviceActive) { audioStatus = "Connect LAN and enable the foreground audio session first."; changed(); return }
        mute()
        previousMode = audio.mode
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setOnAudioFocusChangeListener({ change ->
                if (change != AudioManager.AUDIOFOCUS_GAIN) mute("Audio focus lost - select a device to resume")
            }, handler).build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            audioStatus = "Audio focus unavailable (another call may be active)."; changed(); return
        }
        focus = request
        try {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            modeOwned = true
            if (!audio.setCommunicationDevice(device)) { mute("Android could not select this audio device."); return }
            deviceId = device.id
            val min = AudioTrack.getMinBufferSize(16_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "16 kHz audio output is unavailable" }
            val track = AudioTrack.Builder().setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(16_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(maxOf(min, 2560))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            check(track.state == AudioTrack.STATE_INITIALIZED) { "Audio output could not initialize" }
            output = track
            track.play()
            playing = true
            val job = generation
            val playback = playbackGeneration
            audioThread = Thread({
                try {
                    while (playing && job == generation && playback == playbackGeneration) {
                        val frame = samples.poll(100, TimeUnit.MILLISECONDS) ?: continue
                        if (!routeValid()) { handler.post { if (job == generation && playback == playbackGeneration) mute("Audio route changed - muted for privacy") }; break }
                        var offset = 0
                        while (offset < frame.bytes.size && playing && playback == playbackGeneration) {
                            val written = synchronized(audioLock) {
                                if (frame.epoch != outputEpoch || !playing || playback != playbackGeneration) Int.MIN_VALUE
                                else track.write(frame.bytes, offset, frame.bytes.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                            }
                            if (written == Int.MIN_VALUE) break
                            check(written >= 0) { "Audio output failed ($written)" }
                            offset += written
                            if (written == 0) Thread.sleep(5)
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (e: IllegalStateException) {
                    handler.post { if (job == generation && playback == playbackGeneration) mute(e.message ?: "Audio failed") }
                }
            }, "ptt-playback").apply { isDaemon = true; start() }
            audioStatus = "LISTENING - ${audioDeviceLabel(device.type, device.productName)}; hold PTT to transmit"
        } catch (e: RuntimeException) {
            if (e !is IllegalArgumentException && e !is IllegalStateException && e !is SecurityException) throw e
            mute("Audio unavailable: ${e.message}")
        }
        changed()
    }

    private fun routeValid(): Boolean = Build.VERSION.SDK_INT >= 31 && deviceId != null &&
        audio.communicationDevice?.id == deviceId

    fun startTalking() {
        if (talking) return
        if (!playing || !routeValid() || liveCount == 0 || !serviceActive) {
            audioStatus = "PTT blocked - choose audio, enable the audio session and wait for a live peer."; changed(); return
        }
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            audioStatus = "Microphone permission is required."; changed(); return
        }
        cancelReplay(flush = true)
        val size = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (size <= 0) { audioStatus = "16 kHz microphone capture unavailable."; changed(); return }
        try {
            val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16_000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(size, 2560))
            input = recorder
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Microphone could not initialize" }
            recorder.startRecording()
            talking = true
            val job = generation
            val capture = ++captureGeneration
            val token = captureGate.begin()
            val session = link ?: error("LAN disconnected")
            val selected = channel
            recordThread = Thread({
                val start = SystemClock.elapsedRealtime()
                var problem: String? = null
                try {
                    while (captureGate.active(token) && job == generation && SystemClock.elapsedRealtime() - start < 30_000) {
                        if (!routeValid() || session.livePeers().isEmpty()) break
                        val bytes = ByteArray(640)
                        var count = 0
                        while (count < bytes.size && captureGate.active(token)) {
                            val n = recorder.read(bytes, count, bytes.size - count, AudioRecord.READ_BLOCKING)
                            check(n > 0) { "Microphone stopped (${n})" }
                            count += n
                        }
                        if (count == bytes.size) captureGate.transmit(token) {
                            session.send(CommsCipher.Message(CommsCipher.Kind.AUDIO, selected, random.nextLong(), bytes))
                        }
                    }
                } catch (e: Exception) {
                    if (e !is java.io.IOException && e !is IllegalStateException && e !is SecurityException) throw e
                    problem = "PTT stopped: ${e.message}"
                } finally {
                    val failure = problem
                    handler.post {
                        if (job == generation && capture == captureGeneration) {
                            stopTalking()
                            if (failure != null) { audioStatus = failure; changed() }
                        }
                    }
                }
            }, "ptt-capture").apply { isDaemon = true; start() }
            audioStatus = "TRANSMITTING - release to stop (30 second limit)"
        } catch (e: RuntimeException) {
            if (e !is IllegalStateException && e !is IllegalArgumentException && e !is SecurityException) throw e
            stopTalking(); audioStatus = "Microphone unavailable: ${e.message}"
        }
        changed()
    }

    fun stopTalking() {
        captureGate.end()
        captureGeneration++
        val wasTalking = talking
        talking = false
        input?.let {
            try { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() }
            catch (e: IllegalStateException) { Log.w("FieldComms", "Microphone stop failed", e) }
        }
        recordThread?.join(500)
        recordThread = null
        input?.release(); input = null
        if (wasTalking) {
            send(CommsCipher.Message(CommsCipher.Kind.END, channel, random.nextLong(), byteArrayOf()))
            audioStatus = "LISTENING - microphone off"
            changed()
        }
    }

    fun mute(reason: String = "MUTED - choose an audio device") {
        playbackGeneration++
        stopTalking()
        playing = false
        cancelReplay(flush = true)
        audioThread?.interrupt(); audioThread?.join(500); audioThread = null
        output?.let {
            try { it.pause(); it.flush(); it.stop() }
            catch (e: IllegalStateException) { Log.w("FieldComms", "Audio stop failed", e) }
            it.release()
        }
        output = null
        incoming.keys.toList().forEach(::finishClip)
        if (Build.VERSION.SDK_INT >= 31 && modeOwned) audio.clearCommunicationDevice()
        if (modeOwned) { audio.mode = previousMode; modeOwned = false }
        focus?.let(audio::abandonAudioFocusRequest); focus = null
        deviceId = null
        audioStatus = reason
        changed()
    }

    fun replayLast() {
        val clip = replay.list(System.currentTimeMillis()).lastOrNull()
        if (clip == null || !playing || talking) { audioStatus = "Replay needs a received clip and an active output."; changed(); return }
        cancelReplay(flush = true)
        replaying = clip.pcm
        replayQueued = true
        replayOffset = 0
        val job = generation
        val task = object : Runnable {
            override fun run() {
                val pcm = replaying ?: return
                if (job != generation || !playing || talking || !routeValid()) { replaying = null; return }
                if (replayOffset >= pcm.size) { replaying = null; return }
                val end = minOf(pcm.size, replayOffset + 640)
                if (queueAudio(pcm.copyOfRange(replayOffset, end))) replayOffset = end
                handler.postDelayed(this, 20)
            }
        }
        replayTask = task
        handler.post(task)
    }

    private fun queueAudio(bytes: ByteArray) = synchronized(audioLock) { samples.offer(AudioFrame(bytes, outputEpoch)) }

    private fun cancelReplay(flush: Boolean) {
        replayTask?.let(handler::removeCallbacks)
        replayTask = null
        replaying = null
        replayQueued = false
        if (flush) synchronized(audioLock) {
            outputEpoch++
            samples.clear()
            output?.let {
                try {
                    it.pause(); it.flush()
                    if (playing && routeValid()) it.play()
                } catch (e: IllegalStateException) {
                    audioStatus = "Audio flush failed: ${e.message}"
                    Log.w("FieldComms", audioStatus, e)
                }
            }
        }
    }
}

class CommsService : Service() {
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val comms = (application as TrailMindApp).comms
        // Disconnect arrives through startService, which carries no startForeground obligation.
        if (intent?.action == ACTION_STOP) { comms.leave(); stopSelf(startId); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("field-comms", "Field communications", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, CommsService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, "field-comms").setSmallIcon(R.drawable.ic_share)
            .setContentTitle("TrailMind LAN audio session").setContentText("Listening only on your chosen device. Microphone opens only while you hold PTT on screen.")
            .setContentIntent(open).setOngoing(true).addAction(Notification.Action.Builder(null, "Disconnect", stop).build()).build()
        // startForegroundService obliges startForeground even when the session ended before this command arrived.
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(6201, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(6201, notification)
        } catch (e: RuntimeException) {
            if (e !is SecurityException && e !is IllegalStateException) throw e
            comms.serviceFailed("Android refused the audio foreground service: ${e.message}")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!comms.serviceStarted()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId) }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        val comms = (application as TrailMindApp).comms
        // leave() clears serviceActive before stopping us, so only an Android-initiated stop ends the session here.
        if (comms.serviceActive) comms.leave("Audio service stopped")
        super.onDestroy()
    }

    private companion object { const val ACTION_STOP = "STOP" }
}
