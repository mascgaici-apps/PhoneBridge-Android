package com.phonebridge.android

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager

/** Read-only hardware and display snapshot. Visibility does not prove routing permission. */
object DeviceDiagnostics {
    fun snapshot(context: Context): List<Pair<String, String>> {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val hingeSensor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) else null
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val defaultMetrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(defaultMetrics)
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val displays = displayManager.displays
        val displayDetails = displays.joinToString("\n\n") { display -> describeDisplay(display) }
        val presentationDisplays = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        val touchDevices = InputDevice.getDeviceIds().asSequence().mapNotNull { deviceId -> InputDevice.getDevice(deviceId) }
            .filter { !it.isVirtual && (it.sources and InputDevice.SOURCE_TOUCHSCREEN) != 0 }
            .joinToString("\n") { device ->
                val x = device.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHSCREEN)
                val y = device.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHSCREEN)
                "${device.name} [id=${device.id}, descriptor=${device.descriptor}] X=${x?.min ?: "?"}..${x?.max ?: "?"}, Y=${y?.min ?: "?"}..${y?.max ?: "?"}"
            }.ifBlank { "未发现公开的物理触摸屏输入设备" }
        val orientation = when (context.resources.configuration.orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> "横屏"
            Configuration.ORIENTATION_PORTRAIT -> "竖屏"
            else -> "未确定"
        }
        val isFlip5 = Build.MANUFACTURER.equals("samsung", true) && Build.MODEL.startsWith("SM-F731", true)
        return listOf(
            "设备型号" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "目标机型识别" to if (isFlip5) "检测到 Galaxy Z Flip5 系列" else "非 Z Flip5 型号；按通用 Android 能力诊断",
            "Android / One UI 构建" to "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}); ${Build.DISPLAY}; incremental=${Build.VERSION.INCREMENTAL}",
            "系统 Build Fingerprint" to Build.FINGERPRINT,
            "固定折叠 / 无内屏配置" to if (context.getSharedPreferences("phonebridge_device_profile", Context.MODE_PRIVATE).getBoolean("fixed_folded_no_inner", false)) "已启用：不依赖内屏" else "未启用",
            "当前方向" to orientation,
            "默认逻辑屏幕" to "${defaultMetrics.widthPixels} × ${defaultMetrics.heightPixels}, ${defaultMetrics.densityDpi} DPI",
            "系统报告的显示设备" to "${displays.size}\n$displayDetails",
            "显示器标识说明" to "这里的 Display ID 是 Android 逻辑显示编号，不应直接等同于物理内屏/外屏编号；需结合 SurfaceFlinger 的物理显示 ID、端口信息和 InputReader 的 AssociatedDisplay 一起判断。",
            "外接 Presentation 显示设备" to presentationDisplays.size.toString(),
            "物理触摸屏输入设备" to touchDevices,
            "铰链角度传感器" to if (hingeSensor != null) "已报告；存在传感器不代表可改变系统折叠状态" else "未检测到 / 当前系统不支持",
            "USB Host 能力" to if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) "系统报告支持 USB Host；这不等于确认 DisplayPort Alt Mode" else "系统未报告 USB Host 特性",
            "USB-C 视频输出" to "Android 普通应用没有通用 API 可可靠确认 Type-C DP Alt Mode；需以实际连接的外接显示设备为准",
            "外屏显示路由" to "固定折叠模式可通过 Shizuku 请求 cmd device_state 的 CONCURRENT_INNER_DEFAULT 状态（动态读取设备支持状态），再尝试将主逻辑屏镜像到 Flex Window；固件可能拒绝该状态或镜像接口",
            "镜像触控" to "外屏触点按等比例坐标换算后，经 Shizuku shell input -d 0 显式转发到默认逻辑显示屏；-d 0 指逻辑 Display ID，不代表物理内屏触控硬件已关联到该屏。需结合 dumpsys input 的 AssociatedDisplay/viewport 与 SurfaceFlinger 物理显示端口诊断，并在拆除内屏后实测",
            "横屏桌面模式" to "横屏时先镜像系统当前横屏内容；Z Flip5 原生 DeX 支持状态与第三方桌面模式需单独检测，不能仅凭 USB-C 接口推断",
            "屏幕采集" to "双机共享使用 MediaProjection，需目标设备用户确认；本机外屏镜像使用系统 SurfaceControl 路径",
            "运行权限" to "普通应用 + 可选 Shizuku 用户授权；未授权时不执行系统级显示和输入命令"
        )
    }

    private fun describeDisplay(display: Display): String {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        val state = when (display.state) {
            Display.STATE_ON -> "ON"
            Display.STATE_OFF -> "OFF"
            Display.STATE_DOZE -> "DOZE"
            Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
            Display.STATE_UNKNOWN -> "UNKNOWN"
            else -> display.state.toString()
        }
        val modeList = display.supportedModes.joinToString { "${it.physicalWidth}x${it.physicalHeight}@${it.refreshRate}Hz" }
        val flags = buildList {
            if ((display.flags and Display.FLAG_PRESENTATION) != 0) add("PRESENTATION")
            if ((display.flags and Display.FLAG_SECURE) != 0) add("SECURE")
            if ((display.flags and Display.FLAG_PRIVATE) != 0) add("PRIVATE")
        }.joinToString().ifBlank { "无特殊公开标志" }
        return "${display.name} (id=${display.displayId})\n${metrics.widthPixels}x${metrics.heightPixels}, ${metrics.densityDpi} DPI; state=$state; rotation=${display.rotation}; flags=$flags\ncurrent=${display.mode.physicalWidth}x${display.mode.physicalHeight}@${display.refreshRate}Hz; modes=$modeList"
    }
}
