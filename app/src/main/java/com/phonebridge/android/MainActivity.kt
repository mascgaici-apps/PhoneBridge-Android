package com.phonebridge.android

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Initial navigation shell. Each top-level destination groups related operations;
 * device-specific capabilities are implemented behind module boundaries.
 */
class MainActivity : Activity() {
    private lateinit var root: LinearLayout

    private data class Module(val title: String, val description: String, val actions: List<String>)

    private val modules = listOf(
        Module("双机互控", "配对两台安卓设备，切换控制端与被控端，进行屏幕查看和远程操作。", listOf("开始设备配对", "控制附近设备", "被控端救援设置", "连接与重连状态")),
        Module("内屏投射到外屏", "将内屏内容呈现在外屏；内屏不可用时进入专用工作模式。", listOf("启动画面投射", "无可用内屏模式", "触控与导航设置", "恢复默认显示")),
        Module("外屏独立触控板", "把外屏作为独立触控板使用。", listOf("启用触控板", "点击与拖动", "滚动与手势", "灵敏度设置")),
        Module("折叠状态控制", "根据折叠和展开状态管理显示行为。", listOf("折叠模式", "展开模式", "自动切换规则")),
        Module("显示参数管理", "查看设备支持的显示参数并管理可用设置。", listOf("分辨率", "显示密度（DPI）", "刷新率", "恢复显示参数")),
        Module("权限与设备诊断", "检查系统能力、权限和连接环境。", listOf("权限向导", "设备能力检查", "连接诊断", "运行日志"))
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showHome()
    }

    private fun baseLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(24))
        setBackgroundColor(0xFFF5F6F8.toInt())
    }

    private fun showHome() {
        root = baseLayout()
        root.addView(text("Phone Bridge", 28f, true))
        root.addView(text("折叠屏协作与双机救援工具", 14f, false).apply {
            setTextColor(0xFF596273.toInt())
            setPadding(0, dp(4), 0, dp(18))
        })
        modules.forEachIndexed { index, module ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                setBackgroundColor(0xFFFFFFFF.toInt())
                elevation = dp(2).toFloat()
            }
            card.addView(text(module.title, 18f, true))
            card.addView(text(module.description, 13f, false).apply {
                setTextColor(0xFF596273.toInt())
                setPadding(0, dp(5), 0, dp(8))
            })
            card.addView(Button(this).apply {
                text = "进入模块"
                setOnClickListener { showModule(index) }
            })
            root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showModule(index: Int) {
        val module = modules[index]
        root = baseLayout()
        root.addView(Button(this).apply {
            text = "← 返回主菜单"
            setOnClickListener { showHome() }
        })
        root.addView(text(module.title, 24f, true).apply { setPadding(0, dp(12), 0, dp(6)) })
        root.addView(text(module.description, 14f, false).apply {
            setTextColor(0xFF596273.toInt())
            setPadding(0, 0, 0, dp(16))
        })
        module.actions.forEach { action ->
            root.addView(Button(this).apply {
                text = action
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setOnClickListener { if (index == 5 && (action == "设备能力检查" || action == "连接诊断")) showDiagnostics(action) else showNotice(action) }
            }, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(8) })
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showDiagnostics(title: String) {
        root = baseLayout()
        root.addView(Button(this).apply {
            text = "← 返回权限与设备诊断"
            setOnClickListener { showModule(5) }
        })
        root.addView(text(title, 24f, true).apply { setPadding(0, dp(12), 0, dp(12)) })
        DeviceDiagnostics.snapshot(this).forEach { (label, value) ->
            root.addView(text(label, 15f, true).apply { setPadding(0, dp(10), 0, dp(2)) })
            root.addView(text(value, 14f, false).apply {
                setTextColor(0xFF596273.toInt())
                setPadding(0, 0, 0, dp(4))
            })
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showNotice(action: String) {
        root.addView(text("$action：此功能正在开发，尚未启用。", 14f, false).apply {
            setTextColor(0xFF8A4B08.toInt())
            setPadding(0, dp(12), 0, 0)
        })
    }

    private fun text(value: String, size: Float, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(0xFF172033.toInt())
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
