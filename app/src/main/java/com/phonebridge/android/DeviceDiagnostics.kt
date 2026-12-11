package com.phonebridge.android

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * Read-only capability snapshot. Presence of a sensor or display metric is not
 * treated as proof that a device supports cover-screen projection or input injection.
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

        return listOf(
            "设备型号" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "Android 版本" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "屏幕像素" to "${metrics.widthPixels} × ${metrics.heightPixels}",
            "逻辑密度" to "${metrics.densityDpi} DPI",
            "铰链角度传感器" to if (hingeSensor != null) "系统已报告" else "未检测到 / 当前系统不支持",
            "运行模式" to "普通应用权限",
            "屏幕采集" to "需要目标设备用户确认 MediaProjection 授权",
            "远程触控注入" to "需额外系统能力；普通应用不能保证全局注入",
            "外屏投射" to "需进一步检测厂商显示接口；本页不推断设备一定支持"
        )
    }
}
