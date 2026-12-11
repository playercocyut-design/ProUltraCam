package com.livecam.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.TextView

class MainActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var surfaceView: AutoFitSurfaceView
    private lateinit var shutter: View
    private lateinit var status: TextView
    private lateinit var controller: CameraController
    private var askedPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        surfaceView = findViewById(R.id.preview)
        shutter = findViewById(R.id.shutter)
        status = findViewById(R.id.status)

        controller = CameraController(
            this,
            onStatus = { msg -> runOnUiThread { status.text = msg } },
            onBusy = { busy ->
                runOnUiThread {
                    shutter.isEnabled = !busy
                    shutter.alpha = if (busy) 0.4f else 1f
                }
            }
        )

        shutter.isEnabled = false
        shutter.alpha = 0.4f
        shutter.setOnClickListener { controller.shutter() }
        surfaceView.holder.addCallback(this)
    }

    override fun onResume() {
        super.onResume()
        if (hasCameraPermission()) {
            tryStart()
        } else if (!askedPermission) {
            askedPermission = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        } else {
            status.text = "Izin kamera diperlukan. Aktifkan lewat Pengaturan > Aplikasi > LiveCam."
        }
    }

    override fun onPause() {
        controller.close()
        super.onPause()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            tryStart()
        } else {
            status.text = "Izin kamera ditolak. Aplikasi tidak bisa berjalan tanpa izin kamera."
        }
    }

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun tryStart() {
        if (!hasCameraPermission()) return
        if (!controller.prepare()) return
        val ps = controller.previewSize
        surfaceView.setAspectRatio(ps.width, ps.height)
        maybeOpen()
    }

    /** Kamera dibuka hanya saat ukuran buffer Surface sudah sama dengan ukuran preview. */
    private fun maybeOpen() {
        if (!controller.prepared) return
        val holder = surfaceView.holder
        if (!holder.surface.isValid) return
        val frame = holder.surfaceFrame
        val ps = controller.previewSize
        if (frame.width() == ps.width && frame.height() == ps.height) {
            controller.open(holder.surface)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        tryStart()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        maybeOpen()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        controller.close()
    }
}
