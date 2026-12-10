package vn.anbioscan.scanner

import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class MqttRelayClient(
    private val onConnected: () -> Unit,
    private val onDisconnected: (String) -> Unit,
    private val onMessage: (topic: String, payload: String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val connSeq = AtomicInteger(0)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var roomCode: String = ""
    private var packetId = 1
    private var heartbeat: ScheduledExecutorService? = null

    fun connect(room: String) {
        val target = room.trim().uppercase()
        if (target.isEmpty()) return

        stopHeartbeat()
        val mySeq = connSeq.incrementAndGet()
        val old = ws
        ws = null
        old?.close(1000, "reconnect")

        roomCode = target

        val req = Request.Builder()
            .url("wss://broker.emqx.io:8084/mqtt")
            .addHeader("Sec-WebSocket-Protocol", "mqtt")
            .build()

        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (connSeq.get() != mySeq) return
                val clientId = "abs_apk_${System.currentTimeMillis() % 100000}"
                webSocket.send(buildConnectPacket(clientId))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (connSeq.get() != mySeq) return
                parseIncomingPackets(bytes.toByteArray(), webSocket, target)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (connSeq.get() != mySeq) return
                stopHeartbeat()
                ws = null
                onDisconnected("Chưa kết nối")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (connSeq.get() != mySeq) return
                stopHeartbeat()
                ws = null
                onDisconnected("Chưa kết nối")
            }
        })
    }

    fun publishScan(id: Int, answer: String) {
        val socket = ws ?: return
        val room = roomCode
        if (room.isEmpty()) return
        val json = """{"type":"scan","id":$id,"answer":"$answer","ts":${System.currentTimeMillis()}}"""
        publishOn(socket, "bioscan11/v2/$room/to_tv", json)
    }

    private fun publishOn(socket: WebSocket, topic: String, payload: String) {
        val tBytes = topic.toByteArray(Charsets.UTF_8)
        val pBytes = payload.toByteArray(Charsets.UTF_8)
        val body = ByteArrayOutputStream()
        writeUtf8(body, tBytes)
        body.write(pBytes)
        socket.send(wrapPacket(0x30, body.toByteArray()))
    }

    fun disconnect() {
        connSeq.incrementAndGet()
        stopHeartbeat()
        val old = ws
        ws = null
        old?.close(1000, "bye")
    }

    private fun startHeartbeat(socket: WebSocket) {
        stopHeartbeat()
        heartbeat = Executors.newSingleThreadScheduledExecutor()
        heartbeat?.scheduleAtFixedRate({
            socket.send(byteArrayOf(0xC0.toByte(), 0x00).toByteString())
        }, 25, 25, TimeUnit.SECONDS)
    }

    private fun stopHeartbeat() {
        heartbeat?.shutdownNow()
        heartbeat = null
    }

    private fun parseIncomingPackets(data: ByteArray, webSocket: WebSocket, room: String) {
        var pos = 0
        while (pos < data.size) {
            val header = data[pos++].toInt() and 0xFF
            var mult = 1
            var len = 0
            while (pos < data.size) {
                val b = data[pos++].toInt() and 0xFF
                len += (b and 0x7F) * mult
                if ((b and 0x80) == 0) break
                mult *= 128
            }
            if (pos + len > data.size) break
            val type = header ushr 4
            if (type == 2) { // CONNACK
                webSocket.send(buildSubscribePacket("bioscan11/v2/$room/to_phone"))
                startHeartbeat(webSocket)
                val hello = """{"type":"phone_hello","ts":${System.currentTimeMillis()}}"""
                publishOn(webSocket, "bioscan11/v2/$room/to_tv", hello)
                onConnected()
            } else if (type == 3) { // PUBLISH
                val tLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                val tStart = pos + 2
                val topic = String(data, tStart, tLen, Charsets.UTF_8)
                val hasPid = (header and 0x06) != 0
                val pStart = tStart + tLen + (if (hasPid) 2 else 0)
                val pLen = pos + len - pStart
                if (pLen > 0) {
                    val payload = String(data, pStart, pLen, Charsets.UTF_8)
                    onMessage(topic, payload)
                }
            }
            pos += len
        }
    }

    private fun buildConnectPacket(clientId: String): ByteString {
        val body = ByteArrayOutputStream()
        writeUtf8(body, "MQTT".toByteArray())
        body.write(4) // MQTT 3.1.1
        body.write(0x02) // Clean session
        body.write(0); body.write(60) // Keepalive 60s
        writeUtf8(body, clientId.toByteArray(Charsets.UTF_8))
        return wrapPacket(0x10, body.toByteArray())
    }

    private fun buildSubscribePacket(topic: String): ByteString {
        val body = ByteArrayOutputStream()
        val pid = packetId++
        body.write((pid ushr 8) and 0xFF)
        body.write(pid and 0xFF)
        writeUtf8(body, topic.toByteArray(Charsets.UTF_8))
        body.write(0) // QoS 0
        return wrapPacket(0x82, body.toByteArray())
    }

    private fun writeUtf8(out: ByteArrayOutputStream, bytes: ByteArray) {
        out.write((bytes.size ushr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    private fun wrapPacket(header: Int, body: ByteArray): ByteString {
        val out = ByteArrayOutputStream()
        out.write(header)
        var x = body.size
        do {
            var d = x % 128
            x /= 128
            if (x > 0) d = d or 0x80
            out.write(d)
        } while (x > 0)
        out.write(body)
        return out.toByteArray().toByteString()
    }
}
