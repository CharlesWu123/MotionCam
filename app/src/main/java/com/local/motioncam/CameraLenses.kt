package com.local.motioncam

import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import kotlin.math.atan
import kotlin.math.tan

/**
 * 镜头能力探测。
 *
 * 厂商有两类做法：
 * 1. **逻辑多摄**：一颗相机里含多个物理镜头（焦距列表有多项），系统相机的 0.6x / 1x
 *    就是靠这颗相机 + 变焦倍数实现的，`CONTROL_ZOOM_RATIO_RANGE` 下限小于 1 时才能拿到超广角。
 *    这种方式下必须绑定这颗相机再设置倍数，直接绑某颗物理镜头反而拿不到最广的画面。
 * 2. **物理镜头独立暴露**：超广角 / 长焦各自是一颗相机，直接绑定即可。
 *
 * 这里优先用逻辑相机的变焦下限作为超广角（和系统相机一致），长焦仍走单独暴露的物理镜头。
 * 等效倍数按视场角的正切比换算，不能按焦距比——不同镜头传感器尺寸不同。
 */
object CameraLenses {

    /** 一颗可用镜头；info 为 null 表示"绑定默认后置相机再设置 zoomRatio"，否则是独立物理镜头 */
    class Lens(val mode: Settings.LensMode, val factor: Float, val info: CameraInfo?)

    /** 长焦判定：水平视场角上限 */
    private const val TELE_MAX_FOV = 45f
    /** 长焦判定：相对主摄的倍数下限 */
    private const val TELE_MIN_FACTOR = 1.4f

    private class LensSpec(val info: CameraInfo, val factor: Float, val fov: Float)

    /** 设备可用的后置镜头，按倍数从小到大 */
    fun backLenses(provider: ProcessCameraProvider): List<Lens> {
        val backs = provider.availableCameraInfos.filter { isBack(it) }
        if (backs.isEmpty()) return emptyList()
        val logical = backs.firstOrNull { (focalLengths(it)?.size ?: 0) > 1 } ?: backs.first()
        val mainFocal = focalLengths(logical)?.maxOrNull() ?: return emptyList()
        val mainFov = horizontalFov(logical, mainFocal) ?: return emptyList()

        val result = ArrayList<Lens>(3)
        // 主摄：默认后置相机的 1x
        result.add(Lens(Settings.LensMode.MAIN, 1f, null))

        // 长焦：单独暴露的物理镜头
        physicalLenses(backs, logical, mainFov)
            .filter { it.factor >= TELE_MIN_FACTOR && it.fov <= TELE_MAX_FOV }
            .maxByOrNull { it.factor }
            ?.let { result.add(Lens(Settings.LensMode.TELE, it.factor, it.info)) }

        return result.sortedBy { it.factor }
    }

    /** 逻辑相机之外、单独暴露且只有一个焦距的物理镜头 */
    private fun physicalLenses(backs: List<CameraInfo>, logical: CameraInfo, mainFov: Float): List<LensSpec> =
        backs.filter { it != logical }.mapNotNull { info ->
            val focal = focalLengths(info)?.singleOrNull() ?: return@mapNotNull null
            val fov = horizontalFov(info, focal) ?: return@mapNotNull null
            LensSpec(info, factor(mainFov, fov), fov)
        }

    /** 只选中这颗相机的选择器 */
    fun selectorFor(info: CameraInfo) = CameraSelector.Builder()
        .addCameraFilter { infos -> infos.filter { it == info } }
        .build()

    /** 视场角之比换算成等效倍数 */
    private fun factor(mainFov: Float, fov: Float): Float =
        tan(Math.toRadians(mainFov / 2.0)).toFloat() / tan(Math.toRadians(fov / 2.0)).toFloat()

    private fun focalLengths(info: CameraInfo): List<Float>? = try {
        Camera2CameraInfo.from(info)
            .getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.filter { it > 0f }?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
        null
    }

    private fun horizontalFov(info: CameraInfo, focal: Float): Float? = try {
        val size = Camera2CameraInfo.from(info)
            .getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (size == null) null
        else Math.toDegrees(2.0 * atan(size.width / (2.0 * focal))).toFloat()
    } catch (_: Throwable) {
        null
    }

    private fun isBack(info: CameraInfo): Boolean = try {
        CameraSelector.DEFAULT_BACK_CAMERA.filter(listOf(info)).isNotEmpty()
    } catch (_: Exception) {
        false
    }
}
