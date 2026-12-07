package com.trailmind.app

import android.app.Instrumentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.trailmind.app.comms.MeshRadio
import com.trailmind.app.data.Prefs
import com.trailmind.app.ui.NightVision
import com.trailmind.app.ui.Palette
import com.trailmind.app.ui.TerrainView
import com.trailmind.core.comms.MeshProto
import com.trailmind.core.comms.MeshtasticProtocol as Protocol
import com.trailmind.core.geo.LatLon
import com.trailmind.core.geo.TrackPoint
import com.trailmind.core.map.TerrainScene
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object FieldFeatureSmoke {
    fun run(instrumentation: Instrumentation, isolated: Context) {
        fun main(block: () -> Unit) {
            var failure: Throwable? = null
            instrumentation.runOnMainSync { try { block() } catch (e: Throwable) { failure = e } }
            failure?.let { throw it }
        }
        fun await(description: String, condition: () -> Boolean) {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (System.nanoTime() < until) {
                var ready = false
                main { ready = condition() }
                if (ready) return
                Thread.sleep(25)
            }
            error("Timed out: $description")
        }

        main {
            val prefs = Prefs(isolated)
            prefs.redNightMode = true
            check(Prefs(isolated).redNightMode)
            check(Palette.of(isolated).night && Palette.of(isolated).red)
            prefs.redNightMode = false
            check(!Prefs(isolated).redNightMode)
            val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            try {
                val scene = TerrainScene.load(LatLon(51.0, -2.0), 2000.0, 17) { at ->
                    300 + 150 * kotlin.math.cos((at.lon + 2.0) * 120)
                }
                val view = TerrainView(isolated)
                view.scene = scene
                view.route = listOf(TrackPoint(51.0, -2.005), TrackPoint(51.0, -1.995))
                view.layout(0, 0, 640, 480)
                view.draw(Canvas(bitmap))
                val pixels = IntArray(640 * 480)
                bitmap.getPixels(pixels, 0, 640, 0, 0, 640, 480)
                check(pixels.count { it != pixels[0] } > 1000) { "Terrain did not render" }
                val canvas = Canvas(bitmap)
                val layer = canvas.saveLayer(null, NightVision.paint())
                canvas.drawColor(Color.WHITE)
                canvas.restoreToCount(layer)
                check(Color.red(bitmap.getPixel(320, 240)) > 200)
                check(Color.green(bitmap.getPixel(320, 240)) == 0 && Color.blue(bitmap.getPixel(320, 240)) == 0)
                val inverted = canvas.saveLayer(null, NightVision.paint(invert = true))
                canvas.drawColor(Color.WHITE)
                canvas.restoreToCount(inverted)
                check(bitmap.getPixel(320, 240) == Color.BLACK) { "White map background must become black" }
                val redLayer = canvas.saveLayer(null, NightVision.paint())
                val mapLayer = canvas.saveLayer(null, NightVision.paint(invert = true))
                canvas.drawColor(Color.BLACK)
                canvas.restoreToCount(mapLayer)
                canvas.restoreToCount(redLayer)
                check(Color.red(bitmap.getPixel(320, 240)) > 240) { "Map lettering was dimmed twice by nested colour transforms" }
                check(Color.green(bitmap.getPixel(320, 240)) == 0 && Color.blue(bitmap.getPixel(320, 240)) == 0)
            } finally { bitmap.recycle() }
        }

        val radio = AtomicReference<MeshRadio>()
        main { radio.set(MeshRadio(instrumentation.targetContext.applicationContext as TrailMindApp)) }
        val failure = AtomicReference<Throwable?>()
        val sent = CountDownLatch(1)
        ServerSocket(4403, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 8000
            val worker = Thread({
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 8000
                        val input = socket.getInputStream()
                        val output = socket.getOutputStream()
                        fun send(bytes: ByteArray) { output.write(Protocol.frame(bytes)); output.flush() }
                        val request = MeshProto.fields(Protocol.readFrame(input))
                        val configId = MeshProto.number(request, 3) ?: error("No want_config_id")
                        send(byteArrayOf(0x1a, 2, 8, 42))
                        val settings = MeshProto.Writer().bytes(2, byteArrayOf(1)).build()
                        send(MeshProto.Writer().bytes(10, MeshProto.Writer().bytes(2, settings).number(3, 1).build()).build())
                        send(MeshProto.Writer().number(7, configId).build())
                        val outgoing = MeshProto.bytes(MeshProto.fields(Protocol.readFrame(input)), 1) ?: error("No outgoing mesh packet")
                        val fields = MeshProto.fields(outgoing)
                        val id = MeshProto.number(fields, 6, 5) ?: error("No packet id")
                        val data = MeshProto.fields(MeshProto.bytes(fields, 4)!!)
                        check(MeshProto.text(MeshProto.bytes(data, 2)!!) == "Smoke test")
                        val ack = MeshProto.Writer().number(1, 5).bytes(2, MeshProto.Writer().number(3, 0).build()).fixed(6, id).build()
                        send(MeshProto.Writer().bytes(2, MeshProto.Writer().fixed(1, 43).bytes(4, ack).build()).build())
                        sent.countDown()
                        // Keep the fake device connected until the test explicitly disconnects.
                        while (input.read() >= 0) {}
                    }
                } catch (e: Throwable) { failure.set(e); sent.countDown() }
            }, "fake-meshtastic").apply { isDaemon = true; start() }
            try {
                main { radio.get().connectTcp("127.0.0.1") }
                await("radio configuration") { radio.get().ready }
                main {
                    check(!radio.get().simulated)
                    check(radio.get().channels[0]?.security == "PUBLIC / DEFAULT KEY")
                    check(!radio.get().send("Smoke test", 0, radio.get().revision - 1)) { "Stale consent was accepted" }
                    check(radio.get().lines.isEmpty() && radio.get().status.contains("confirm again"))
                    check(radio.get().send("Smoke test", 0, radio.get().revision)) { "Current consent was refused" }
                }
                check(sent.await(8, TimeUnit.SECONDS)) { "No outgoing radio text" }
                failure.get()?.let { throw it }
                await("radio acknowledgment") { radio.get().lines.any { it.state.startsWith("MESH ACK") } }
                main { radio.get().disconnect() }
            } finally {
                main { radio.get().disconnect() }
                worker.join(9000)
                check(!worker.isAlive) { "Fake radio thread did not stop" }
            }
        }
        main {
            radio.get().simulate()
            check(radio.get().ready && radio.get().simulated)
            check(radio.get().nodes.isEmpty())
            check(radio.get().send("No RF", 0, radio.get().revision))
            check(radio.get().lines.any { it.state.contains("simulated") && it.state.contains("ACK") })
            radio.get().disconnect()
            check(!radio.get().ready && radio.get().lines.isEmpty() && radio.get().nodes.isEmpty())
        }
    }
}
