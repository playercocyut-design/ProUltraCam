package com.livecam.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaCodec
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.abs

class CameraController(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val onBusy: (Boolean) -> Unit
) {
    private companion object {
        const val TAG = "LiveCam"
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val executor = Executor { r -> handler?.post(r) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: LiveEncoder? = null
    private var jpegReader: ImageReader? = null
    private var previewSurface: Surface? = null

    private lateinit var choice: LensChoice
    private lateinit var videoSize: Size
    private var jpegSizes: List<Size> = emptyList()
    private var sensorOrientation = 90
    private var flashViaRequest = false
    private var flashCameraId: String? = null
    private var aeLockAvailable = false
    private var fpsRange: Range<Int>? = null
    private var afVideo = false
    private var afPicture = false

    lateinit var previewSize: Size
        private set

    var prepared = false
        private set

    @Volatile private var opening = false
    @Volatile private var busy = false
    @Volatile private var stillBytes: ByteArray? = null

    // ---------------------------------------------------------------- persiapan

    fun prepare(): Boolean {
        if (prepared) return true

        val search = LensSelector.find(manager)
        val c = search.choice
        if (c == null) {
            onStatus(
                "Lensa ultrawide fisik TIDAK ditemukan lewat API kamera di perangkat ini. " +
                    "Aplikasi sengaja tidak memakai zoom digital sebagai pengganti.\n\n" +
                    "Kamera belakang yang terdeteksi:\n" + search.report
            )
            return false
        }
        choice = c

        val map = c.lensChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map == null) {
            onStatus("Konfigurasi stream lensa ultrawide tidak tersedia.")
            return false
        }
        val codecSizes: List<Size> =
            (map.getOutputSizes(MediaCodec::class.java) ?: map.getOutputSizes(SurfaceTexture::class.java))
                ?.toList() ?: emptyList()
        val previewSizes: List<Size> = map.getOutputSizes(SurfaceHolder::class.java)?.toList() ?: codecSizes
        val jpegAll: List<Size> = map.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
        if (codecSizes.isEmpty() || previewSizes.isEmpty() || jpegAll.isEmpty()) {
            onStatus("Ukuran output lensa ultrawide tidak tersedia.")
            return false
        }

        videoSize = pickSize(codecSizes)
        previewSize = pickSize(previewSizes)

        val wide = jpegAll.filter { it.width * 9 == it.height * 16 }
            .sortedByDescending { it.width * it.height }
        val pool = if (wide.isNotEmpty()) wide else jpegAll.sortedByDescending { it.width * it.height }
        jpegSizes = listOfNotNull(
            pool.firstOrNull { it.width * it.height <= 8_500_000 },
            pool.firstOrNull { it.width * it.height <= 2_300_000 },
            pool.lastOrNull()
        ).distinct()

        sensorOrientation = c.lensChars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        aeLockAvailable = c.openChars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true

        val ranges = c.openChars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        fpsRange = ranges?.filter { it.upper == 30 }?.minByOrNull { abs(it.lower - 15) }
            ?: ranges?.maxByOrNull { it.upper }

        val af = c.openChars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        afVideo = af?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true
        afPicture = af?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true

        // LED: lewat request kamera yang dibuka; bila tidak ada, lewat kamera belakang lain yang punya flash.
        flashViaRequest = c.openChars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        flashCameraId = if (flashViaRequest) null else
            manager.cameraIdList.firstOrNull { it != c.openId && hasBackFlash(it) }

        prepared = true
        return true
    }

    private fun hasBackFlash(id: String): Boolean {
        return try {
            val ch = manager.getCameraCharacteristics(id)
            ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } catch (e: Exception) {
            false
        }
    }

    private fun pickSize(sizes: List<Size>): Size {
        val within = sizes.filter { it.width <= 1920 && it.height <= 1080 }.ifEmpty { sizes }
        val wide = within.filter { it.width * 9 == it.height * 16 }
        return wide.ifEmpty { within }.maxByOrNull { it.width * it.height }!!
    }

    // ------------------------------------------------------------------- buka

    @SuppressLint("MissingPermission")
    fun open(surface: Surface) {
        if (!prepared || opening || device != null) return
        opening = true
        busy = false
        previewSurface = surface

        val t = HandlerThread("livecam-camera").also { it.start() }
        thread = t
        handler = Handler(t.looper)

        try {
            manager.openCamera(choice.openId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    try {
                        val enc = LiveEncoder(videoSize.width, videoSize.height, sensorOrientation)
                        enc.start()
                        encoder = enc
                        startSession(0)
                    } catch (e: Exception) {
                        fail("Encoder video gagal dibuat: ${e.message}")
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    close()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    fail("Kamera error (kode $error)")
                }
            }, handler)
        } catch (e: Exception) {
            fail("Gagal membuka kamera: ${e.message}")
        }
    }

    private fun startSession(attempt: Int) {
        val dev = device ?: return
        val enc = encoder ?: return
        val prev = previewSurface ?: return
        val size = jpegSizes[attempt]

        jpegReader?.close()
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage()
            if (img != null) {
                try {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    stillBytes = bytes
                } finally {
                    img.close()
                }
            }
        }, handler)
        jpegReader = reader

        val outputs = listOf(prev, enc.inputSurface, reader.surface).map { s ->
            OutputConfiguration(s).also { oc -> choice.physicalId?.let { oc.setPhysicalCameraId(it) } }
        }

        val cfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        s.setRepeatingRequest(buildRecordRequest(false, false), null, handler)
                                                var msg = (if (choice.isUltrawide) "Siap • ultrawide" else "MODE UJI • lensa utama (BUKAN ultrawide)") +
                            " ${choice.fovDeg.toInt()}° • foto ${size.width}x${size.height}"
                        if (!flashViaRequest && flashCameraId == null) {
                            msg += "\nPERINGATAN: LED flash tidak ditemukan, kedipan tidak akan terjadi."
                        }
                        onStatus(msg)
                        onBusy(false)
                    } catch (e: Exception) {
                        fail("Preview gagal dimulai: ${e.message}")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (attempt + 1 < jpegSizes.size) {
                        startSession(attempt + 1)
                    } else {
                        fail("Konfigurasi sesi kamera gagal (kombinasi preview + video + foto tidak didukung).")
                    }
                }
            }
        )
        dev.createCaptureSession(cfg)
    }

    private fun buildRecordRequest(torch: Boolean, aeLock: Boolean): CaptureRequest {
        val b = device!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        b.addTarget(previewSurface!!)
        b.addTarget(encoder!!.inputSurface)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        fpsRange?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        if (afVideo) b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        if (aeLockAvailable) b.set(CaptureRequest.CONTROL_AE_LOCK, aeLock)
        b.set(
            CaptureRequest.FLASH_MODE,
            if (torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
        )
        return b.build()
    }

    // ---------------------------------------------------------------- shutter

    fun shutter() {
        handler?.post { startLive() }
    }

    private fun startLive() {
        val s = session ?: return
        val dev = device ?: return
        val enc = encoder ?: return
        val h = handler ?: return
        if (busy) return

        val t0 = enc.latestPts
        if (t0 <= 0L) {
            onStatus("Belum ada frame video, coba lagi.")
            return
        }
        busy = true
        onBusy(true)
        onStatus("Merekam Live Photo…")
        stillBytes = null

        // Kunci exposure agar kedipan LED tampak jelas di video.
        setState(torch = false, lock = true)
        captureStill(s, dev)

        // Tepat 2 kedipan, semuanya jatuh DI DALAM jendela 1,25 dtk setelah shutter.
        h.postDelayed({ setState(torch = true, lock = true) }, 200)   // kedipan 1 nyala
        h.postDelayed({ setState(torch = false, lock = true) }, 380)  // kedipan 1 mati
        h.postDelayed({ setState(torch = true, lock = true) }, 540)   // kedipan 2 nyala
        h.postDelayed({ setState(torch = false, lock = true) }, 720)  // kedipan 2 mati
        h.postDelayed({ setState(torch = false, lock = false) }, 1000) // lepas kunci exposure

        waitPostRoll(t0, SystemClock.uptimeMillis())
    }

    private fun captureStill(s: CameraCaptureSession, dev: CameraDevice) {
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(jpegReader!!.surface)
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            if (afPicture) b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
            b.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
            b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            s.capture(b.build(), null, handler)
        } catch (e: Exception) {
            Log.e(TAG, "Capture foto gagal", e)
            onStatus("Gagal mengambil foto: ${e.message}")
        }
    }

    private fun setState(torch: Boolean, lock: Boolean) {
        val s = session ?: return
        if (!flashViaRequest) {
            val id = flashCameraId
            if (id != null) {
                try {
                    manager.setTorchMode(id, torch)
                } catch (e: Exception) {
                    Log.e(TAG, "setTorchMode gagal", e)
                }
            }
        }
        try {
            s.setRepeatingRequest(buildRecordRequest(torch && flashViaRequest, lock), null, handler)
        } catch (e: Exception) {
            Log.e(TAG, "setRepeatingRequest gagal", e)
        }
    }

    private fun waitPostRoll(t0: Long, startMs: Long) {
        val h = handler ?: return
        val enc = encoder ?: return
        val done = enc.latestPts >= t0 + LiveEncoder.POST_US
        val timeout = SystemClock.uptimeMillis() - startMs > 6000
        if (done || timeout) {
            finish(t0)
        } else {
            h.postDelayed({ waitPostRoll(t0, startMs) }, 50)
        }
    }

    private fun finish(t0: Long) {
        val enc = encoder ?: return
        val jpeg = stillBytes
        onStatus("Menyimpan…")
        Thread {
            try {
                if (jpeg == null) throw IllegalStateException("Foto tidak diterima dari kamera")
                val tmp = File(context.cacheDir, "clip_${System.currentTimeMillis()}.mp4")
                val stillUs = enc.buildClip(t0, tmp)
                    ?: throw IllegalStateException("Buffer video kosong")
                val name = "LIVE_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                MediaSaver.save(context, jpeg, tmp, stillUs, name)
                tmp.delete()
                onStatus("Tersimpan: $name\n(.jpg di Pictures/LiveCam, .mp4 di Movies/LiveCam)")
            } catch (e: Exception) {
                Log.e(TAG, "Simpan gagal", e)
                onStatus("Gagal menyimpan: ${e.message}")
            } finally {
                busy = false
                onBusy(false)
            }
        }.start()
    }

    // ------------------------------------------------------------------ tutup

    private fun fail(msg: String) {
        Log.e(TAG, msg)
        onStatus(msg)
        close()
    }

    fun close() {
        busy = false
        try { handler?.removeCallbacksAndMessages(null) } catch (e: Exception) { }
        if (!flashViaRequest) {
            val id = flashCameraId
            if (id != null) {
                try { manager.setTorchMode(id, false) } catch (e: Exception) { }
            }
        }
        try { session?.close() } catch (e: Exception) { }
        session = null
        try { device?.close() } catch (e: Exception) { }
        device = null
        try { jpegReader?.close() } catch (e: Exception) { }
        jpegReader = null
        try { encoder?.stop() } catch (e: Exception) { }
        encoder = null
        try { thread?.quitSafely() } catch (e: Exception) { }
        thread = null
        handler = null
        opening = false
        onBusy(true)
    }
}
