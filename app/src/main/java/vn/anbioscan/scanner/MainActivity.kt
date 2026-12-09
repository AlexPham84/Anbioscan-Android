package vn.anbioscan.scanner

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.util.Size
import android.view.MotionEvent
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
    private val qrReader = MultiFormatReader()

    private var camera: Camera? = null
    private var torchOn = false
    private var qrPairingMode = false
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
                runOnUiThread {
                    binding.tvConnStatus.text = "Đã kết nối TV"
                    binding.tvConnStatus.setTextColor(0xFF34D399.toInt())
                }
            },
            onDisconnected = { msg ->
                runOnUiThread {
                    binding.tvConnStatus.text = msg
                    binding.tvConnStatus.setTextColor(0xFFFBBF24.toInt())
                }
            },
            onMessage = { _, _ -> }
        )

        binding.btnConnect.setOnClickListener {
            val code = binding.etRoomCode.text.toString().trim().uppercase()
            if (code.isNotEmpty()) mqtt.connect(code)
        }
        binding.btnScanQr.setOnClickListener {
            qrPairingMode = !qrPairingMode
            binding.btnScanQr.text = if (qrPairingMode) "Hủy QR" else "Quét QR"
            binding.tvScanStats.text = if (qrPairingMode) "Đưa camera vào mã QR trên TV..." else "Sẵn sàng quét thẻ"
        }
        binding.btnZoom1.setOnClickListener { camera?.cameraControl?.setZoomRatio(1.0f) }
        binding.btnZoom2.setOnClickListener { camera?.cameraControl?.setZoomRatio(2.0f) }
        binding.btnTorch.setOnClickListener {
            torchOn = !torchOn
            camera?.cameraControl?.enableTorch(torchOn)
        }
        binding.btnRemotePrev.setOnClickListener { mqtt.publishCommand("prev") }
        binding.btnRemoteReveal.setOnClickListener { mqtt.publishCommand("reveal") }
        binding.btnRemoteNext.setOnClickListener { mqtt.publishCommand("next") }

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

            if (qrPairingMode) {
                val intY = IntArray(w * h) { i -> yBytes[i].toInt() and 0xFF }
                val src = RGBLuminanceSource(w, h, intY)
                try {
                    val res = qrReader.decodeWithState(BinaryBitmap(HybridBinarizer(src)))
                    val raw = res.text ?: ""
                    val room = Uri.parse(raw).getQueryParameter("scan")
                        ?: raw.substringAfter("scan=", "").substringBefore("&").ifEmpty { raw.trim() }
                    if (room.isNotEmpty()) {
                        qrPairingMode = false
                        runOnUiThread {
                            binding.btnScanQr.text = "Quét QR"
                            binding.etRoomCode.setText(room.uppercase())
                            mqtt.connect(room)
                            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                        }
                    }
                } catch (_: Exception) {}
                return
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
            if (found.isNotEmpty()) {
                runOnUiThread {
                    binding.tvScanStats.text = "Nhận ${found.size} thẻ: " + found.joinToString(" ") { "#%03d:%s".format(it.id, it.answer) }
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
