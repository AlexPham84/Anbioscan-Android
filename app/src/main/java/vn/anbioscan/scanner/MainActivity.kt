package vn.anbioscan.scanner

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.zxing.*
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import vn.anbioscan.scanner.databinding.ActivityMainBinding
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val detector = ArUcoDetector()
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 75)
    private val qrReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true
            )
        )
    }

    private var camera: Camera? = null
    @Volatile private var activeRoom: String = ""
    @Volatile private var connectingRoom: String = ""
    @Volatile private var isConnected: Boolean = false
    @Volatile private var isConnecting: Boolean = false
    @Volatile private var connectStartedMs: Long = 0L
    @Volatile private var qrCooldownUntilMs: Long = 0L
    private var frameCounter: Int = 0
    private var lastQrAttemptMs: Long = 0L
    private val lastSentMap = HashMap<String, Long>()

    // Reusable frame buffers
    private var yBuf = ByteArray(0)
    private var smallBuf = ByteArray(0)

    private lateinit var mqtt: MqttRelayClient

    private val requestPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera()
        else Toast.makeText(this, "Cần cấp quyền Camera để quét thẻ!", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        mqtt = MqttRelayClient(
            onConnected = {
                isConnecting = false
                isConnected = true
                activeRoom = connectingRoom
                runOnUiThread {
                    binding.tvRoomCode.text = activeRoom
                    binding.tvRoomCode.visibility = View.VISIBLE
                    binding.tvConnStatus.text = "Đã kết nối"
                    binding.tvConnStatus.setTextColor(0xFF34D399.toInt())
                }
            },
            onDisconnected = { _ ->
                isConnecting = false
                isConnected = false
                runOnUiThread {
                    binding.tvConnStatus.text = "Chưa kết nối"
                    binding.tvConnStatus.setTextColor(0xFFFBBF24.toInt())
                    if (activeRoom.isEmpty()) {
                        binding.tvRoomCode.visibility = View.GONE
                    }
                }
            },
            onMessage = { _, payload ->
                if (payload.contains("\"session_end\"") || payload.contains("\"disconnect\"")) {
                    isConnecting = false
                    isConnected = false
                    activeRoom = ""
                    connectingRoom = ""
                    qrCooldownUntilMs = System.currentTimeMillis() + 3000L
                    mqtt.disconnect()
                    runOnUiThread {
                        binding.tvRoomCode.text = ""
                        binding.tvRoomCode.visibility = View.GONE
                        binding.tvConnStatus.text = "Chưa kết nối"
                        binding.tvConnStatus.setTextColor(0xFFFBBF24.toInt())
                        binding.overlayView.updateDetections(emptyList(), 1, 1)
                    }
                }
            }
        )

        // Tap preview to focus
        binding.previewView.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_UP) {
                val factory = binding.previewView.meteringPointFactory
                val pt = factory.createPoint(ev.x, ev.y)
                camera?.cameraControl?.startFocusAndMetering(
                    FocusMeteringAction.Builder(pt).build()
                )
            }
            true
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }
            val analyzer = ImageAnalysis.Builder()
                .setTargetResolution(Size(1280, 720))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analyzer.setAnalyzer(cameraExecutor) { image ->
                processFrame(image)
            }

            provider.unbindAll()
            camera = provider.bindToLifecycle(
                this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analyzer
            )
        }, ContextCompat.getMainExecutor(this))
    }

    private fun extractRoomFromQr(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val byUri = try { Uri.parse(trimmed).getQueryParameter("scan") } catch (_: Exception) { null }
        val candidate = when {
            !byUri.isNullOrBlank() -> byUri
            trimmed.contains("scan=") -> trimmed.substringAfter("scan=").substringBefore("&")
            trimmed.matches(Regex("^[A-Za-z0-9_-]{4,16}$")) -> trimmed
            else -> ""
        }
        return candidate.trim().uppercase()
    }

    private fun decodeQrFromLuminance(data: ByteArray, w: Int, h: Int): String? {
        val src = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
        try {
            return qrReader.decodeWithState(BinaryBitmap(HybridBinarizer(src))).text
        } catch (_: Exception) {
        } finally {
            qrReader.reset()
        }
        // Fallback: GlobalHistogramBinarizer excels on close-up large QR codes & LCD screens
        try {
            return qrReader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(src))).text
        } catch (_: Exception) {
        } finally {
            qrReader.reset()
        }
        return null
    }

    private fun tryAutoPairFromQr(
        small: ByteArray,
        sw: Int,
        sh: Int,
        rawY: ByteArray,
        rawW: Int,
        rawH: Int,
        alsoTryFullRes: Boolean
    ): Boolean {
        val now = System.currentTimeMillis()
        if (now < qrCooldownUntilMs || now - lastQrAttemptMs < 60L) return false
        lastQrAttemptMs = now

        val text = decodeQrFromLuminance(small, sw, sh)
            ?: if (alsoTryFullRes) decodeQrFromLuminance(rawY, rawW, rawH) else null

        if (text != null) {
            val room = extractRoomFromQr(text)
            if (room.isEmpty()) return false
            // Guard: never re-trigger connect while already connecting or connected to the same room
            if (isConnected && room == activeRoom) return false
            if (isConnecting && room == connectingRoom && (now - connectStartedMs < 6000L)) return true

            isConnecting = true
            connectStartedMs = now
            connectingRoom = room
            runOnUiThread {
                binding.tvRoomCode.text = room
                binding.tvRoomCode.visibility = View.VISIBLE
                binding.tvConnStatus.text = "Đang kết nối..."
                binding.tvConnStatus.setTextColor(0xFFFBBF24.toInt())
                tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            }
            mqtt.connect(room)
            return true
        }
        return false
    }

    /**
     * Single-pass 2x downsample + upright rotation (4x fewer pixels than full-res rotation).
     */
    private fun downsampleAndRotate2x(
        rawY: ByteArray,
        w: Int,
        h: Int,
        rotDeg: Int
    ): Triple<ByteArray, Int, Int> {
        val hw = w / 2
        val hh = h / 2
        val sw = if (rotDeg == 90 || rotDeg == 270) hh else hw
        val sh = if (rotDeg == 90 || rotDeg == 270) hw else hh
        val need = sw * sh
        if (smallBuf.size < need) smallBuf = ByteArray(need)
        val out = smallBuf

        when (rotDeg) {
            90 -> {
                for (sy in 0 until sh) {
                    val rx = sy * 2
                    val outRow = sy * sw
                    for (sx in 0 until sw) {
                        val ry = (hh - 1 - sx) * 2
                        out[outRow + sx] = rawY[ry * w + rx]
                    }
                }
            }
            270 -> {
                for (sy in 0 until sh) {
                    val rx = (hw - 1 - sy) * 2
                    val outRow = sy * sw
                    for (sx in 0 until sw) {
                        val ry = sx * 2
                        out[outRow + sx] = rawY[ry * w + rx]
                    }
                }
            }
            180 -> {
                for (sy in 0 until sh) {
                    val ry = (hh - 1 - sy) * 2
                    val rawRow = ry * w
                    val outRow = sy * sw
                    for (sx in 0 until sw) {
                        val rx = (hw - 1 - sx) * 2
                        out[outRow + sx] = rawY[rawRow + rx]
                    }
                }
            }
            else -> {
                for (sy in 0 until sh) {
                    val rawRow = (sy * 2) * w
                    val outRow = sy * sw
                    for (sx in 0 until sw) {
                        out[outRow + sx] = rawY[rawRow + sx * 2]
                    }
                }
            }
        }
        return Triple(out, sw, sh)
    }

    private fun processFrame(image: ImageProxy) {
        try {
            val plane = image.planes[0]
            val w = image.width
            val h = image.height
            val rowStride = plane.rowStride
            val buf = plane.buffer
            val total = w * h
            if (yBuf.size < total) yBuf = ByteArray(total)
            val yBytes = yBuf
            if (rowStride == w) {
                buf.get(yBytes, 0, total)
            } else {
                val row = ByteArray(rowStride)
                for (r in 0 until h) {
                    buf.get(row, 0, minOf(rowStride, buf.remaining()))
                    System.arraycopy(row, 0, yBytes, r * w, w)
                }
            }

            frameCounter++
            val rot = image.imageInfo.rotationDegrees
            val (small, sw, sh) = downsampleAndRotate2x(yBytes, w, h, rot)

            if (!isConnected) {
                if (tryAutoPairFromQr(small, sw, sh, yBytes, w, h, (frameCounter and 1) == 1)) return
                binding.overlayView.updateDetections(emptyList(), sw, sh)
                return
            } else if (frameCounter % 12 == 0) {
                if (tryAutoPairFromQr(small, sw, sh, yBytes, w, h, false)) return
            }

            // Alternate adaptive bias (7 / 4) for both crisp paper cards and backlit LCD screens
            val bias = if ((frameCounter and 1) == 0) 7 else 4
            val found = detector.detectHybrid(small, sw, sh, yBytes, w, h, rot, 2, bias)
            binding.overlayView.updateDetections(found, sw, sh)

            val now = System.currentTimeMillis()
            for (c in found) {
                val key = "${c.id}_${c.answer}"
                val prev = lastSentMap[key] ?: 0L
                if (now - prev > 1200L) {
                    lastSentMap[key] = now
                    mqtt.publishScan(c.id, c.answer)
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP, 60)
                }
            }
        } finally {
            image.close()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mqtt.disconnect()
        cameraExecutor.shutdown()
        tone.release()
    }
}
