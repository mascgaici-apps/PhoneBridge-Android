package com.phonebridge.android

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager

/**
 * Read-only capability snapshot. A reported display is not proof that the
 * vendor permits arbitrary window routing or remote input on that display.
 */
object DeviceDiagnostics {
    fun snapshot(context: Context): List<Pair<String, String>> {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val hingeSensor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
        } else null

        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)

        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val displays = displayManager.displays
        val displaySummary = displays.joinToString("; ") { display ->
            val mode = display.mode
            "${display.name}: ${mode.physicalWidth}×${mode.physicalHeight} @ ${display.refreshRate}Hz"
        }.ifBlank { "系统未报告可用显示设备" }

        val presentationDisplays = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        return listOf(
            "设备型号" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "目标机型识别" to if (Build.MANUFACTURER.equals("samsung", ignoreCase = true) && Build.MODEL.startsWith("SM-F731", ignoreCase = true)) "检测到 Galaxy Z Flip5 系列" else "非 Z Flip5 型号；可作为通用 Android 设备使用",
            "固定折叠 / 无内屏配置" to if (context.getSharedPreferences("phonebridge_device_profile", Context.MODE_PRIVATE).getBoolean("fixed_folded_no_inner", false)) "用户已启用：不依赖内屏" else "未启用（默认普通设备模式）",
            "Android 版本" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "默认屏幕像素" to "${metrics.widthPixels} × ${metrics.heightPixels}",
            "逻辑密度" to "${metrics.densityDpi} DPI",
            "当前可见显示设备" to displaySummary,
            "外接演示显示设备数量" to presentationDisplays.size.toString(),
            "铰链角度传感器" to if (hingeSensor != null) "系统已报告，可读取折叠角度" else "未检测到 / 当前系统不支持",
            "运行模式" to "普通应用权限",
            "屏幕采集" to "需要目标设备用户确认 MediaProjection 授权",
            "远程触控注入" to "需额外系统能力；普通应用不能保证全局注入",
            "外屏投射" to "显示设备可见性不等于厂商允许窗口路由；仍需机型验证",
            "无内屏设备提示" to "拆除内屏后，Android 仍可能保留原内屏逻辑显示区域；需验证封面屏应用运行策略、窗口路由与触控可达性"
        )
    }
}
