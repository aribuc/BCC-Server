package de.bccfamilie.kalender

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContract
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * QR scanner without Google services: Camera2 + ZXing, all on the phone.
 * (The Google code scanner needs Play services and does not exist on phones without GApps.)
 * The same file is in every app of the family; only the package differs.
 */

/** Finds a QR code in a grey camera frame (Y plane, `rowStride` bytes per row). Null = none found. */
fun decodeQr(y: ByteArray, width: Int, height: Int, rowStride: Int): String? {
    val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true))
    }
    val source = PlanarYUVLuminanceSource(y, rowStride, height, 0, 0, width, height, false)
    return try {
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    } catch (e: Exception) {
        null
    }
}

/** `rememberLauncherForActivityResult(ScanQr()) { text -> ... }` - text is null when cancelled. */
class ScanQr : ActivityResultContract<Unit, String?>() {
    override fun createIntent(context: Context, input: Unit) = Intent(context, QrScanActivity::class.java)
    override fun parseResult(resultCode: Int, intent: Intent?): String? =
        if (resultCode == Activity.RESULT_OK) intent?.getStringExtra(QrScanActivity.RESULT) else null
}

class QrScanActivity : Activity() {
    companion object {
        const val RESULT = "qr"
        private const val ASK_CAMERA = 1
    }

    private lateinit var preview: TextureView
    private lateinit var hint: TextView
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    @Volatile private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        preview = TextureView(this)
        hint = TextView(this).apply {
            text = "QR-Code ins Bild halten"
            setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
            setPadding(32, 48, 32, 48); setBackgroundColor(0x88000000.toInt())
        }
        val cancel = Button(this).apply { text = "Abbrechen"; setOnClickListener { finish() } }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(preview, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(hint, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(cancel, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 96 })
        })
    }

    private var asked = false

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start()
        else if (!asked) { asked = true; requestPermissions(arrayOf(Manifest.permission.CAMERA), ASK_CAMERA) }   // once: the answer "no" comes back here, too
    }

    override fun onPause() {
        stop()
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == ASK_CAMERA && results.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            hint.text = "Ohne Kamera-Zugriff kann die App keinen Code scannen. Du kannst den Code auch eintippen."
        }
    }

    private fun start() {
        if (thread != null) return
        thread = HandlerThread("qr-scan").also { it.start(); handler = Handler(it.looper) }
        if (preview.isAvailable) open() else preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = open()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
    }

    private fun stop() {
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        session = null; camera = null; reader = null
        thread?.quitSafely(); thread = null; handler = null
    }

    /** Size closest to 1280x720 (enough for a QR code on a screen, light on the CPU). */
    private fun pick(sizes: Array<Size>): Size =
        sizes.filter { it.width >= 640 }.minByOrNull { abs(it.width * it.height - 1280 * 720) } ?: sizes.first()

    private fun noCamera() = runOnUiThread { hint.text = "Die Kamera konnte nicht starten. Bitte den Code eintippen." }

    /** Another app holds the camera, or the page was closed meanwhile: a hint instead of a crash. */
    private fun open() = try { openCamera() } catch (e: Exception) { noCamera() }

    private fun openCamera() {
        val h = handler ?: return
        val mgr = getSystemService(CameraManager::class.java)
        val id = mgr.cameraIdList.firstOrNull {
            mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: mgr.cameraIdList.firstOrNull()
        if (id == null) { hint.text = "Keine Kamera gefunden. Bitte den Code eintippen."; return }
        val map = mgr.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val size = pick(map.getOutputSizes(ImageFormat.YUV_420_888))
        fitPreview(size)
        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { reader = it }
        r.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            val text = img.use {
                val plane = it.planes[0]
                val buf = plane.buffer
                val bytes = ByteArray(buf.remaining()).also { b -> buf.get(b) }
                if (done) null else decodeQr(bytes, it.width, it.height, plane.rowStride)
            }
            if (text != null && !done) {
                done = true
                runOnUiThread { setResult(RESULT_OK, Intent().putExtra(RESULT, text)); finish() }
            }
        }, h)
        try {
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) { camera = cam; try { session(cam, size, r) } catch (e: Exception) { noCamera() } }
                override fun onDisconnected(cam: CameraDevice) { cam.close() }
                override fun onError(cam: CameraDevice, error: Int) {
                    cam.close(); runOnUiThread { hint.text = "Die Kamera konnte nicht starten. Bitte den Code eintippen." }
                }
            }, h)
        } catch (e: SecurityException) {
            hint.text = "Ohne Kamera-Zugriff kann die App keinen Code scannen."
        }
    }

    private fun session(cam: CameraDevice, size: Size, r: ImageReader) {
        val tex = preview.surfaceTexture ?: return
        tex.setDefaultBufferSize(size.width, size.height)
        val shown = Surface(tex)
        val h = handler ?: return
        val exec = Executor { h.post(it) }
        val outputs = listOf(OutputConfiguration(shown), OutputConfiguration(r.surface))
        cam.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, exec,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(shown); addTarget(r.surface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }.build()
                    s.setRepeatingRequest(req, null, h)
                    } catch (_: Exception) {}
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    runOnUiThread { hint.text = "Die Kamera konnte nicht starten. Bitte den Code eintippen." }
                }
            }))
    }

    /** Portrait: the camera picture is turned upright by the system, so the view gets the flipped aspect ratio. */
    private fun fitPreview(size: Size) = runOnUiThread {
        val parent = preview.parent as? FrameLayout ?: return@runOnUiThread
        val w = parent.width.takeIf { it > 0 } ?: return@runOnUiThread
        preview.layoutParams = FrameLayout.LayoutParams(w, w * size.width / size.height, Gravity.CENTER)
    }
}
