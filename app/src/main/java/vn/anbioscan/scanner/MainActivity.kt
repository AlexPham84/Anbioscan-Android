package vn.anbioscan.scanner

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import vn.anbioscan.scanner.databinding.ActivityMainBinding
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val detector = ArUcoDetector()
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 75)
    private val qrScanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
    )

    private var camera: Camera? = null
    @Volatile private var activeRoom: String = ""
    @Volatile private var connectingRoom: String = ""
    @Volatile private var isConnected: Boolean = false
    @Volatile private var isConnecting: Boolean = false
    @Volatile private var connectStartedMs: Long = 0L
    @Volatile private var qrCooldownUntilMs: Long = 0L
    private var frameCounter: Int = 0
    private val lastSentMap = HashMap<String, Long>()

    // Reusable frame buffers for ArUco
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

        // Optional hidden fallback: tap status text to enter room code manually if needed
        binding.tvConnStatus.setOnClickListener {
            val input = EditText(this).apply {
                hint = "VD: BIO1234"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                setText(activeRoom.ifEmpty { connectingRoom })
            }
            AlertDialog.Builder(this)
                .setTitle("Nhập mã phòng")
                .setView(input)
                .setPositiveButton("Kết nối") { _, _ ->
                    val code = input.text.toString().trim().uppercase()
                    if (code.isNotEmpty()) initiateRoomConnect(code)
                }
                .setNegativeButton("Hủy", null)
                .show()
        }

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

    private fun initiateRoomConnect(room: String) {
        val now = System.currentTimeMillis()
        if (room.isEmpty()) return
        if (isConnected && room == activeRoom) return
        if (isConnecting && room == connectingRoom && (now - connectStartedMs < 6000L)) return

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

    @OptIn(ExperimentalGetImage::class)
    private fun processFrame(image: ImageProxy) {
        frameCounter++
        val now = System.currentTimeMillis()
        val rot = image.imageInfo.rotationDegrees

        // When not connected yet (or every 20th frame to allow switching rooms), use Google ML Kit for instant QR pairing
        val shouldScanQr = (!isConnected && now >= qrCooldownUntilMs) || (isConnected && frameCounter % 20 == 0 && now >= qrCooldownUntilMs)
        if (shouldScanQr) {
            val mediaImage = image.image
            if (mediaImage != null) {
                val inputImage = InputImage.fromMediaImage(mediaImage, rot)
                qrScanner.process(inputImage)
                    .addOnSuccessListener { barcodes ->
                        for (bc in barcodes) {
                            val raw = bc.rawValue ?: continue
                            val room = extractRoomFromQr(raw)
                            if (room.isNotEmpty() && room != activeRoom) {
                                initiateRoomConnect(room)
                                break
                            }
                        }
                    }
                    .addOnCompleteListener {
                        image.close()
                    }
                if (!isConnected) {
                    binding.overlayView.updateDetections(emptyList(), 1, 1)
                }
                return
            }
        }

        try {
            if (!isConnected) return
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

            val (small, sw, sh) = downsampleAndRotate2x(yBytes, w, h, rot)
            val bias = if ((frameCounter and 1) == 0) 7 else 4
            val found = detector.detectHybrid(small, sw, sh, yBytes, w, h, rot, 2, bias)
            binding.overlayView.updateDetections(found, sw, sh)

            val ts = System.currentTimeMillis()
            for (c in found) {
                val key = "${c.id}_${c.answer}"
                val prev = lastSentMap[key] ?: 0L
                if (ts - prev > 1200L) {
                    lastSentMap[key] = ts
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
        qrScanner.close()
        cameraExecutor.shutdown()
        tone.release()
    }
}
