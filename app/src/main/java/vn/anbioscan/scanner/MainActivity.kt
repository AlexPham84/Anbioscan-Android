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
import com.google.zxing.common.HybridBinarizer
import vn.anbioscan.scanner.databinding.ActivityMainBinding
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val detector = ArUcoDetector()
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 75)
    private val qrReader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    private var camera: Camera? = null
    @Volatile private var activeRoom: String = ""
    @Volatile private var connectingRoom: String = ""
    @Volatile private var isConnected: Boolean = false
    @Volatile private var qrCooldownUntilMs: Long = 0L
    private var frameCounter: Int = 0
    private var lastQrAttemptMs: Long = 0L
    private val lastSentMap = HashMap<String, Long>()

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

    private fun tryAutoPairFromQr(yBytes: ByteArray, w: Int, h: Int): Boolean {
        val now = System.currentTimeMillis()
        if (now < qrCooldownUntilMs || now - lastQrAttemptMs < 200L) return false
        lastQrAttemptMs = now
        return try {
            val src = PlanarYUVLuminanceSource(yBytes, w, h, 0, 0, w, h, false)
            val res = qrReader.decodeWithState(BinaryBitmap(HybridBinarizer(src)))
            val room = extractRoomFromQr(res.text ?: "")
            if (room.isNotEmpty() && (room != activeRoom || !isConnected)) {
                connectingRoom = room
                runOnUiThread {
                    binding.tvRoomCode.text = room
                    binding.tvRoomCode.visibility = View.VISIBLE
                    binding.tvConnStatus.text = "Đang kết nối..."
                    binding.tvConnStatus.setTextColor(0xFFFBBF24.toInt())
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                }
                mqtt.connect(room)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        } finally {
            qrReader.reset()
        }
    }

    private fun processFrame(image: ImageProxy) {
        try {
            val plane = image.planes[0]
            val w = image.width
            val h = image.height
            val rowStride = plane.rowStride
            val buf = plane.buffer
            val yBytes = ByteArray(w * h)
            if (rowStride == w) {
                buf.get(yBytes)
            } else {
                val row = ByteArray(rowStride)
                for (r in 0 until h) {
                    buf.get(row, 0, minOf(rowStride, buf.remaining()))
                    System.arraycopy(row, 0, yBytes, r * w, w)
                }
            }

            frameCounter++

            if (!isConnected) {
                if (tryAutoPairFromQr(yBytes, w, h)) return
                binding.overlayView.updateDetections(emptyList(), w, h)
                return
            } else if (frameCounter % 10 == 0) {
                if (tryAutoPairFromQr(yBytes, w, h)) return
            }

            val rot = image.imageInfo.rotationDegrees
            val (scanBytes, sw, sh) = rotateGrayIfNeeded(yBytes, w, h, rot)
            val found = detector.detect(scanBytes, sw, sh, 9)
            binding.overlayView.updateDetections(found, sw, sh)

            val now = System.currentTimeMillis()
            for (c in found) {
                val key = "${c.id}_${c.answer}"
                val prev = lastSentMap[key] ?: 0L
                if (now - prev > 1500L) {
                    lastSentMap[key] = now
                    mqtt.publishScan(c.id, c.answer)
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP, 60)
                }
            }
        } finally {
            image.close()
        }
    }

    private fun rotateGrayIfNeeded(src: ByteArray, w: Int, h: Int, deg: Int): Triple<ByteArray, Int, Int> {
        if (deg == 0) return Triple(src, w, h)
        if (deg == 90) {
            val out = ByteArray(w * h)
            for (y in 0 until h) for (x in 0 until w) out[x * h + (h - 1 - y)] = src[y * w + x]
            return Triple(out, h, w)
        }
        if (deg == 270) {
            val out = ByteArray(w * h)
            for (y in 0 until h) for (x in 0 until w) out[(w - 1 - x) * h + y] = src[y * w + x]
            return Triple(out, h, w)
        }
        val out = ByteArray(w * h)
        for (i in src.indices) out[src.size - 1 - i] = src[i]
        return Triple(out, w, h)
    }

    override fun onDestroy() {
        super.onDestroy()
        mqtt.disconnect()
        cameraExecutor.shutdown()
        tone.release()
    }
}
