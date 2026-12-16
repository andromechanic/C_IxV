@file:Suppress("UnsafeOptInUsageError")

package com.lenscam.app

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Size
import kotlin.math.hypot

/** One back camera as the phone's firmware exposes it to apps. */
data class BackLens(
    val id: String,
    val equivMm: Float,          // 35mm-equivalent focal length
    val megapixels: Float,
    val zoomMin: Float,
    val zoomMax: Float,
    val ois: Boolean,
    val fixedFocus: Boolean,
    val physicalIds: Set<String>,
    val maxJpeg: Size?
)

/**
 * Reads what the phone really exposes. Reference hardware (vivo X200 FE):
 *  - Main      50 MP Sony IMX921, 23 mm eq., f/1.9, 1/1.56"
 *  - Telephoto 50 MP Sony IMX882 periscope, 70 mm eq. (3x), f/2.7, OIS
 *  - Ultrawide  8 MP, 15 mm eq., f/2.0, fixed focus
 *  - Front     50 MP, 20 mm eq., autofocus
 * vivo decides which of these a third-party app may open, so the app
 * detects them at runtime instead of assuming.
 */
object DeviceProfile {
    const val DEFAULT_MAIN_MM = 23f

    fun backLenses(ctx: Context): List<BackLens> {
        val cm = ctx.getSystemService(CameraManager::class.java) ?: return emptyList()
        val out = mutableListOf<BackLens>()
        for (id in cm.cameraIdList) {
            try {
                val c = cm.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: continue
                val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: continue
                val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: continue
                val zr = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
                val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val jpeg = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.JPEG)
                    ?.maxByOrNull { it.width.toLong() * it.height }
                out.add(
                    BackLens(
                        id = id,
                        equivMm = f * 43.27f / hypot(size.width, size.height),
                        megapixels = pix.width.toFloat() * pix.height / 1_000_000f,
                        zoomMin = zr?.lower ?: 1f,
                        zoomMax = zr?.upper ?: 1f,
                        ois = ois,
                        fixedFocus = minFocus == 0f,
                        physicalIds = c.physicalCameraIds,
                        maxJpeg = jpeg
                    )
                )
            } catch (_: Exception) {
            }
        }
        return out
    }

    fun mainEquiv(lenses: List<BackLens>): Float =
        lenses.minByOrNull { Math.abs(it.equivMm - 24f) }?.equivMm ?: DEFAULT_MAIN_MM

    fun report(ctx: Context): String {
        val sb = StringBuilder()
        sb.append("Device: ${Build.MANUFACTURER} ${Build.MODEL}\n")
        sb.append("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        sb.append("SoC: ${Build.HARDWARE} / ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "?"}\n\n")

        val cm = ctx.getSystemService(CameraManager::class.java)
        sb.append("CAMERAS\n")
        for (id in cm.cameraIdList) {
            try {
                val c = cm.getCameraCharacteristics(id)
                val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    else -> "ext"
                }
                val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                val zr = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                val eq = if (f != null && size != null) f * 43.27f / hypot(size.width, size.height) else 0f
                val jpeg = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }
                val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
                val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                sb.append(
                    "id=$id $facing  f=${f}mm  eq=%.0fmm  sensor=${pix?.width}x${pix?.height}  " .format(eq) +
                        "zoom=${zr?.lower}-${zr?.upper}  maxJPEG=${jpeg?.width}x${jpeg?.height}  " +
                        "OIS=$ois  AF=${minFocus > 0f}  physical=${c.physicalCameraIds}\n"
                )
            } catch (e: Exception) {
                sb.append("id=$id (not readable: ${e.javaClass.simpleName})\n")
            }
        }

        sb.append("\nFULL DETAIL (logical + physical cameras, incl. max-resolution mode)\n")
        val allIds = LinkedHashSet<String>()
        for (id in cm.cameraIdList) {
            allIds.add(id)
            try { allIds.addAll(cm.getCameraCharacteristics(id).physicalCameraIds) } catch (_: Exception) {}
        }
        for (id in allIds) {
            try {
                val c = cm.getCameraCharacteristics(id)
                val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                val eq = if (f != null && size != null) f * 43.27f / hypot(size.width, size.height) else 0f
                val normal = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }
                val maxRes = if (Build.VERSION.SDK_INT >= 31)
                    c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                        ?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }
                else null
                val maxPix = if (Build.VERSION.SDK_INT >= 31)
                    c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION) else null
                val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.joinToString(",") ?: "?"
                sb.append(
                    "id=$id f=${f}mm eq=%.0fmm pixels=${pix?.width}x${pix?.height} ".format(eq) +
                        "normalJPEG=${normal?.width}x${normal?.height} " +
                        "maxResJPEG=${maxRes?.width}x${maxRes?.height} maxResPixels=${maxPix?.width}x${maxPix?.height} " +
                        "OIS=$ois AF=${minFocus > 0f} caps=[$caps]\n"
                )
            } catch (e: Exception) {
                sb.append("id=$id (not readable: ${e.javaClass.simpleName})\n")
            }
        }

        val sm = ctx.getSystemService(SensorManager::class.java)
        sb.append("\nSENSORS (${sm.getSensorList(Sensor.TYPE_ALL).size} total)\n")
        val wanted = listOf(
            "Accelerometer" to Sensor.TYPE_ACCELEROMETER,
            "Gyroscope" to Sensor.TYPE_GYROSCOPE,
            "Gravity" to Sensor.TYPE_GRAVITY,
            "Rotation" to Sensor.TYPE_ROTATION_VECTOR,
            "Magnetometer" to Sensor.TYPE_MAGNETIC_FIELD,
            "Light" to Sensor.TYPE_LIGHT,
            "Proximity" to Sensor.TYPE_PROXIMITY
        )
        for ((label, type) in wanted) {
            val s = sm.getDefaultSensor(type)
            sb.append("$label: ${s?.name ?: "none"}\n")
        }
        return sb.toString()
    }
}
