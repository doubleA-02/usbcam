package com.example.usbcam

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

private const val PORT = 8080
private const val JPEG_QUALITY = 85

/** Holds the latest JPEG frame and wakes up client threads when a new one arrives. */
object FrameHub {
    private val lock = Object()
    private var jpeg: ByteArray? = null
    private var seq = 0L

    fun publish(data: ByteArray) = synchronized(lock) {
        jpeg = data
        seq++
        lock.notifyAll()
    }

    /** Blocks until a frame newer than [lastSeq] exists. Returns (seq, bytes). */
    fun next(lastSeq: Long): Pair<Long, ByteArray> = synchronized(lock) {
        while (seq == lastSeq || jpeg == null) lock.wait()
        Pair(seq, jpeg!!)
    }
}

class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        previewView = PreviewView(this)
        val label = TextView(this).apply {
            text = "USB webcam đang chạy\nTrên máy tính: adb forward tcp:$PORT tcp:$PORT\nOBS: http://127.0.0.1:$PORT/"
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0x99000000.toInt())
            setPadding(24, 12, 24, 12)
        }
        val root = FrameLayout(this)
        root.addView(previewView, ViewGroup.LayoutParams(-1, -1))
        root.addView(label, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        setContentView(root)

        startServer()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) startCamera() else permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(1920, 1080),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                            )
                        ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(analysisExecutor) { image ->
                try {
                    FrameHub.publish(image.toJpeg())
                } finally {
                    image.close()
                }
            }

            provider.unbindAll()
            provider.bindToLifecycle(
                this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
            )
        }, ContextCompat.getMainExecutor(this))
    }

    /** Local-only HTTP server (127.0.0.1) so nothing is exposed on Wi-Fi. */
    private fun startServer() {
        Thread {
            val server = ServerSocket(PORT, 5, InetAddress.getByName("127.0.0.1"))
            while (true) {
                val client = server.accept()
                Thread { serveClient(client) }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun serveClient(socket: Socket) {
        try {
            socket.use { s ->
                // Read and ignore the HTTP request headers.
                val reader = s.getInputStream().bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: return
                    if (line.isEmpty()) break
                }
                val out = s.getOutputStream().buffered()
                out.write(
                    ("HTTP/1.1 200 OK\r\n" +
                        "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                        "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray()
                )
                var last = -1L
                while (true) {
                    val (seq, jpeg) = FrameHub.next(last)
                    last = seq
                    out.write(
                        ("--frame\r\nContent-Type: image/jpeg\r\n" +
                            "Content-Length: ${jpeg.size}\r\n\r\n").toByteArray()
                    )
                    out.write(jpeg)
                    out.write("\r\n".toByteArray())
                    out.flush()
                }
            }
        } catch (_: Exception) {
            // Client disconnected; just end this thread.
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
    }
}

/** YUV_420_888 -> NV21 -> JPEG, rotated upright if the sensor requires it. */
private fun ImageProxy.toJpeg(): ByteArray {
    val w = width
    val h = height
    val nv21 = ByteArray(w * h * 3 / 2)
    var pos = 0

    val yPlane = planes[0]
    val yBuf = yPlane.buffer
    for (row in 0 until h) {
        yBuf.position(row * yPlane.rowStride)
        yBuf.get(nv21, pos, w)
        pos += w
    }

    val uPlane = planes[1]
    val vPlane = planes[2]
    val uBuf = uPlane.buffer
    val vBuf = vPlane.buffer
    for (row in 0 until h / 2) {
        for (col in 0 until w / 2) {
            nv21[pos++] = vBuf.get(row * vPlane.rowStride + col * vPlane.pixelStride)
            nv21[pos++] = uBuf.get(row * uPlane.rowStride + col * uPlane.pixelStride)
        }
    }

    val baos = ByteArrayOutputStream()
    YuvImage(nv21, ImageFormat.NV21, w, h, null)
        .compressToJpeg(Rect(0, 0, w, h), JPEG_QUALITY, baos)
    val jpeg = baos.toByteArray()

    val rotation = imageInfo.rotationDegrees
    if (rotation == 0) return jpeg

    // Slower path: only used when the phone isn't held in its natural sensor orientation.
    val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
    val rotated = android.graphics.Bitmap.createBitmap(
        bmp, 0, 0, bmp.width, bmp.height,
        Matrix().apply { postRotate(rotation.toFloat()) }, true
    )
    val out = ByteArrayOutputStream()
    rotated.compress(android.graphics.Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
    return out.toByteArray()
}
