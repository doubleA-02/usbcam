package com.example.usbcam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

private const val PORT = 8080

/** One connected viewer (OBS). */
class StreamClient(val socket: Socket) {
    val queue = ArrayBlockingQueue<ByteArray>(240)
    @Volatile var needKey = true
}

/** Fans encoded video out to every connected client. */
object Hub {
    val clients = CopyOnWriteArrayList<StreamClient>()
    @Volatile var requestKey: (() -> Unit)? = null

    fun publish(data: ByteArray, key: Boolean) {
        for (c in clients) {
            if (c.needKey) {
                if (!key) continue
                c.needKey = false
            }
            if (!c.queue.offer(data)) { // viewer too slow: drop backlog, resume at next key frame
                c.queue.clear()
                c.needKey = true
                requestKey?.invoke()
            }
        }
    }

    fun closeAll() {
        for (c in clients) {
            try { c.socket.close() } catch (_: Exception) {}
        }
        clients.clear()
    }
}

/** A SurfaceView that keeps a 16:9 shape. */
class AspectSurfaceView(context: Context) : SurfaceView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mw = MeasureSpec.getSize(widthMeasureSpec)
        val mh = MeasureSpec.getSize(heightMeasureSpec)
        var w = mw
        var h = mw * 9 / 16
        if (h > mh) {
            h = mh
            w = mh * 16 / 9
        }
        setMeasuredDimension(w, h)
    }
}

class MainActivity : Activity() {

    private class CamInfo(val id: String, val label: String, val chars: CameraCharacteristics)

    private lateinit var camManager: CameraManager
    private val cams = ArrayList<CamInfo>()
    private var sizes: List<Size> = emptyList()
    private var fpsOptions: List<Int> = emptyList()
    private val bitrateOptions = listOf(4, 8, 12, 16, 20, 30, 40) // Mbps

    private lateinit var camSpinner: Spinner
    private lateinit var resSpinner: Spinner
    private lateinit var fpsSpinner: Spinner
    private lateinit var bitrateSpinner: Spinner
    private lateinit var startButton: Button
    private lateinit var statusView: TextView
    private lateinit var previewView: AspectSurfaceView

    @Volatile private var previewReady = false
    @Volatile private var streaming = false

    private val camThread = HandlerThread("camera").also { it.start() }
    private val camHandler = Handler(camThread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var codec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var encoderThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        camManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        buildUi()
        loadCameras()
        startServer()
    }

    // ---------------------------------------------------------------- UI

    private fun buildUi() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        fun label(t: String) = TextView(this).apply {
            text = t
            setTextColor(0xFFBBBBBB.toInt())
            textSize = 13f
            setPadding(0, dp(10), 0, 0)
        }

        fun listener(block: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = block(pos)
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        camSpinner = Spinner(this)
        resSpinner = Spinner(this)
        fpsSpinner = Spinner(this)
        bitrateSpinner = Spinner(this)
        camSpinner.onItemSelectedListener = listener { onCameraSelected(it) }
        resSpinner.onItemSelectedListener = listener { onResolutionSelected(it) }

        setItems(bitrateSpinner, bitrateOptions.map { "$it Mbps" }, bitrateOptions.indexOf(16))

        startButton = Button(this).apply {
            text = "Bắt đầu"
            setOnClickListener { if (streaming) stopStreaming() else startStreaming() }
        }
        statusView = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            setPadding(0, dp(12), 0, 0)
            text = "Chọn thông số rồi bấm Bắt đầu."
        }
        val help = TextView(this).apply {
            setTextColor(0xFF888888.toInt())
            textSize = 12f
            setPadding(0, dp(16), 0, 0)
            text = "Máy tính: adb forward tcp:$PORT tcp:$PORT\n" +
                "OBS: Media Source → http://127.0.0.1:$PORT/  (Input Format: mpegts)"
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
            addView(label("Camera")); addView(camSpinner)
            addView(label("Độ phân giải")); addView(resSpinner)
            addView(label("Tốc độ khung hình (fps)")); addView(fpsSpinner)
            addView(label("Bitrate")); addView(bitrateSpinner)
            addView(startButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
            addView(statusView)
            addView(help)
        }

        previewView = AspectSurfaceView(this)
        previewView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                holder.setFixedSize(1280, 720)
                previewReady = true
            }
            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                previewReady = false
                stopStreaming()
            }
        })

        val frame = FrameLayout(this)
        frame.addView(previewView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF000000.toInt())
            addView(ScrollView(this@MainActivity).apply { addView(panel) }, LinearLayout.LayoutParams(0, -1, 1f))
            addView(frame, LinearLayout.LayoutParams(0, -1, 1f))
        }
        setContentView(root)
    }

    private fun setItems(sp: Spinner, items: List<String>, selected: Int) {
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        sp.setSelection(selected.coerceIn(0, maxOf(0, items.size - 1)))
    }

    private fun status(msg: String) = runOnUiThread { statusView.text = msg }

    // ---------------------------------------------------- camera options

    private fun loadCameras() {
        for (id in camManager.cameraIdList) {
            val chars = camManager.getCameraCharacteristics(id)
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            if (caps == null ||
                !caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
            ) continue
            val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "sau"
                CameraCharacteristics.LENS_FACING_FRONT -> "trước"
                else -> "ngoài"
            }
            cams.add(CamInfo(id, "Camera $id ($facing)", chars))
        }
        cams.sortBy { if (it.label.contains("sau")) 0 else 1 }
        if (cams.isEmpty()) {
            status("Không tìm thấy camera.")
            return
        }
        setItems(camSpinner, cams.map { it.label }, 0)
    }

    private fun streamMap(c: CameraCharacteristics) =
        c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

    private fun onCameraSelected(pos: Int) {
        val cam = cams.getOrNull(pos) ?: return
        val map = streamMap(cam.chars)
        val all: List<Size> = map?.getOutputSizes(MediaCodec::class.java)?.toList()
            ?: map?.getOutputSizes(SurfaceTexture::class.java)?.toList()
            ?: emptyList()
        val usable = all.filter { it.width in 640..3840 }
        val wide = usable.filter { it.width * 9 == it.height * 16 }
        sizes = (if (wide.isNotEmpty()) wide else usable).sortedByDescending { it.width * it.height }
        val def = sizes.indexOfFirst { it.width == 1920 && it.height == 1080 }.coerceAtLeast(0)
        setItems(resSpinner, sizes.map { "${it.width}x${it.height}" }, def)
    }

    private fun onResolutionSelected(pos: Int) {
        val cam = cams.getOrNull(camSpinner.selectedItemPosition) ?: return
        val size = sizes.getOrNull(pos) ?: return
        val previous = fpsOptions.getOrNull(fpsSpinner.selectedItemPosition)

        val ranges = cam.chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: emptyArray()
        var maxFps = 1000
        try {
            val d = streamMap(cam.chars)?.getOutputMinFrameDuration(MediaCodec::class.java, size) ?: 0L
            if (d > 0) maxFps = (1_000_000_000.0 / d + 0.5).toInt()
        } catch (_: Exception) {}

        var opts = ranges.map { it.upper }.distinct().filter { it in 5..maxFps }.sorted()
        if (opts.isEmpty()) opts = listOf(30)
        fpsOptions = opts

        val wanted = if (previous != null && opts.contains(previous)) previous
        else if (opts.contains(30)) 30
        else opts.last()
        setItems(fpsSpinner, opts.map { "$it fps" }, opts.indexOf(wanted))
    }

    private fun fpsRange(cam: CamInfo, fps: Int): Range<Int>? {
        val ranges = cam.chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        return ranges.filter { it.upper == fps }.maxByOrNull { it.lower }
    }

    // ------------------------------------------------------- streaming

    @SuppressLint("MissingPermission")
    private fun startStreaming() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        if (!previewReady || !previewView.holder.surface.isValid) {
            status("Khung xem trước chưa sẵn sàng, thử lại sau 1 giây.")
            return
        }
        val cam = cams.getOrNull(camSpinner.selectedItemPosition) ?: return
        val size = sizes.getOrNull(resSpinner.selectedItemPosition) ?: return
        val fps = fpsOptions.getOrNull(fpsSpinner.selectedItemPosition) ?: return
        val mbps = bitrateOptions[bitrateSpinner.selectedItemPosition]

        stopStreaming()
        try {
            setupEncoder(size, fps, mbps)
            startButton.text = "Dừng"
            status("Đang mở camera…")
            camManager.openCamera(cam.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    createSession(d, cam, size, fps)
                }
                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    status("Camera bị ngắt kết nối.")
                    runOnUiThread { stopStreaming() }
                }
                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    status("Lỗi camera (mã $error).")
                    runOnUiThread { stopStreaming() }
                }
            }, camHandler)
        } catch (e: Exception) {
            stopStreaming()
            status("Lỗi: ${e.message}\nThử giảm độ phân giải hoặc fps.")
        }
    }

    private fun buildFormat(size: Size, fps: Int, mbps: Int, cbr: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, mbps * 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger("prepend-sps-pps-to-idr-frames", 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (cbr) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }

    private fun setupEncoder(size: Size, fps: Int, mbps: Int) {
        var c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            c.configure(buildFormat(size, fps, mbps, true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            c.release()
            c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(buildFormat(size, fps, mbps, false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        encoderSurface = c.createInputSurface()
        c.start()
        codec = c

        Hub.requestKey = {
            try {
                c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            } catch (_: Exception) {}
        }

        val desc = "${size.width}x${size.height} @ $fps fps"
        val mux = TsMuxer()
        streaming = true
        encoderThread = Thread {
            val info = MediaCodec.BufferInfo()
            var config: ByteArray? = null
            var basePts = -1L
            var frames = 0
            var bytes = 0L
            var lastTick = System.nanoTime()
            try {
                while (streaming) {
                    val now = System.nanoTime()
                    if (now - lastTick >= 1_000_000_000L) {
                        val secs = (now - lastTick) / 1e9
                        val txt = String.format(
                            "Đang phát %s\n%.1f fps thực tế, %.1f Mbps, %d OBS đang xem",
                            desc, frames / secs, bytes * 8 / secs / 1e6, Hub.clients.size
                        )
                        status(txt)
                        frames = 0; bytes = 0; lastTick = now
                    }
                    val idx = c.dequeueOutputBuffer(info, 10_000)
                    if (idx < 0) continue
                    val buf = c.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buf.get(data)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            config = data
                        } else {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            if (basePts < 0) basePts = info.presentationTimeUs
                            val au = if (key && config != null) config + data else data
                            Hub.publish(mux.mux(au, info.presentationTimeUs - basePts, key), key)
                            frames++
                            bytes += data.size
                        }
                    }
                    c.releaseOutputBuffer(idx, false)
                }
            } catch (_: Exception) {
            }
        }.also { it.start() }
    }

    @Suppress("DEPRECATION")
    private fun createSession(d: CameraDevice, cam: CamInfo, size: Size, fps: Int) {
        val enc = encoderSurface
        val prev = previewView.holder.surface
        if (enc == null || !prev.isValid) {
            status("Không có surface để quay.")
            return
        }
        try {
            d.createCaptureSession(listOf(enc, prev), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val req = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        req.addTarget(enc)
                        req.addTarget(prev)
                        fpsRange(cam, fps)?.let { req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                        req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        s.setRepeatingRequest(req.build(), null, camHandler)
                    } catch (e: Exception) {
                        status("Lỗi khi bắt đầu quay: ${e.message}")
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    status("Camera không hỗ trợ ${size.width}x${size.height} @ $fps fps cùng lúc.\nHãy thử fps hoặc độ phân giải thấp hơn.")
                    runOnUiThread { stopStreaming() }
                }
            }, camHandler)
        } catch (e: Exception) {
            status("Lỗi tạo phiên camera: ${e.message}")
            runOnUiThread { stopStreaming() }
        }
    }

    private fun stopStreaming() {
        streaming = false
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        encoderThread?.let { try { it.join(1000) } catch (_: Exception) {} }
        encoderThread = null
        codec?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        codec = null
        try { encoderSurface?.release() } catch (_: Exception) {}
        encoderSurface = null
        Hub.requestKey = null
        Hub.closeAll()
        runOnUiThread { startButton.text = "Bắt đầu" }
    }

    // ---------------------------------------------------------- server

    private fun startServer() {
        Thread {
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
                while (true) {
                    val client = server.accept()
                    Thread { serveClient(client) }.start()
                }
            } catch (e: Exception) {
                status("Không mở được cổng $PORT: ${e.message}")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun serveClient(socket: Socket) {
        val c = StreamClient(socket)
        try {
            socket.tcpNoDelay = true
            val reader = socket.getInputStream().bufferedReader()
            while (true) {
                val line = reader.readLine() ?: return
                if (line.isEmpty()) break
            }
            val out = socket.getOutputStream()
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n" +
                    "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray()
            )
            out.flush()
            Hub.clients.add(c)
            Hub.requestKey?.invoke()
            while (!socket.isClosed) {
                val chunk = c.queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                out.write(chunk)
            }
        } catch (_: Exception) {
        } finally {
            Hub.clients.remove(c)
            try { socket.close() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------- lifecycle

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startStreaming()
        }
    }

    override fun onStop() {
        super.onStop()
        stopStreaming()
    }

    override fun onDestroy() {
        super.onDestroy()
        camThread.quitSafely()
    }
}
