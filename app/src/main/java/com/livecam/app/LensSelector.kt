package com.livecam.app

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.hypot

data class LensChoice(
    val openId: String,          // ID yang dibuka lewat openCamera()
    val physicalId: String?,     // tidak null bila lensa hanya ada sebagai lensa fisik di kamera logis
    val openChars: CameraCharacteristics,
    val lensChars: CameraCharacteristics,
    val equiv35mm: Float,
    val fovDeg: Float
)

data class LensSearch(val choice: LensChoice?, val report: String)

/**
 * Mencari lensa ultrawide FISIK: lensa belakang dengan sudut pandang terlebar.
 * Selain ID yang terdaftar, ID 0-9 juga dicoba (sebagian firmware menyembunyikan ID).
 * Tidak ada zoom digital sebagai pengganti.
 */
object LensSelector {
    private const val FULL_FRAME_DIAG_MM = 43.27f
    private const val ULTRAWIDE_MAX_EQUIV_MM = 19f

    fun find(manager: CameraManager): LensSearch {
        val candidates = ArrayList<LensChoice>()
        val report = StringBuilder()
        val listed = manager.cameraIdList
        val probeIds = (listed.toList() + (0..9).map { it.toString() }).distinct()

        report.append("ID terdaftar resmi: ")
            .append(if (listed.isEmpty()) "(kosong)" else listed.joinToString(", "))
            .append('\n')

        for (id in probeIds) {
            val hidden = !listed.contains(id)
            val chars = try {
                manager.getCameraCharacteristics(id)
            } catch (e: Exception) {
                if (hidden) {
                    report.append("• ID ").append(id).append(" (tersembunyi): ditolak sistem\n")
                }
                continue
            }

            val tag = if (hidden) " (tersembunyi, DITERIMA)" else ""
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) {
                report.append("• ID ").append(id).append(tag).append(": bukan kamera belakang\n")
                continue
            }

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val compatible = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
            val eq = equivalent(chars)

            if (compatible && eq != null) {
                candidates.add(LensChoice(id, null, chars, chars, eq.first, eq.second))
            }
            report.append("• ID ").append(id).append(tag).append(": ")
                .append(describe(eq, compatible)).append('\n')

            if (caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                for (pid in chars.physicalCameraIds) {
                    if (probeIds.contains(pid)) continue
                    val pc = try {
                        manager.getCameraCharacteristics(pid)
                    } catch (e: Exception) {
                        continue
                    }
                    val peq = equivalent(pc)
                    if (peq != null) {
                        candidates.add(LensChoice(id, pid, chars, pc, peq.first, peq.second))
                    }
                    report.append("• ID ").append(id).append(" → lensa fisik ").append(pid)
                        .append(": ").append(describe(peq, true)).append('\n')
                }
            }
        }

        val widest = candidates.minByOrNull { it.equiv35mm }
        val reference = candidates.firstOrNull { it.openId == "0" && it.physicalId == null }
        val isUltrawide = widest != null && (
            widest.equiv35mm <= ULTRAWIDE_MAX_EQUIV_MM ||
                (reference != null && widest.equiv35mm <= reference.equiv35mm * 0.7f)
            )
        return LensSearch(if (isUltrawide) widest else null, report.toString())
    }

    /** Pair(setara-mm-35, FOV diagonal derajat) */
    private fun equivalent(c: CameraCharacteristics): Pair<Float, Float>? {
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return null
        val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val diag = hypot(size.width, size.height)
        if (f <= 0f || diag <= 0f) return null
        val eq = f * FULL_FRAME_DIAG_MM / diag
        val fov = (2.0 * atan((diag / (2f * f)).toDouble()) * 180.0 / PI).toFloat()
        return Pair(eq, fov)
    }

    private fun describe(eq: Pair<Float, Float>?, compatible: Boolean): String {
        val base = if (eq == null) {
            "data lensa tidak tersedia"
        } else {
            "setara %.0f mm, FOV %.0f°".format(eq.first, eq.second)
        }
        return if (compatible) base else "$base (bukan kamera warna / depth)"
    }
}
