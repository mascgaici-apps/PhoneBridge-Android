package com.phonebridge.android

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * PhoneBridge deliberately exposes only three top-level destinations.
 * Related operations live inside their parent module to keep navigation simple.
 */
class MainActivity : Activity() {
    private lateinit var root: LinearLayout

    private data class Module(
        val title: String,
        val summary: String,
        val groups: List<Pair<String, List<String>>>
    )

    private val modules = listOf(
        Module(
            "双机互控 / 同屏",
            "连接两台安卓手机，在一台设备上查看并操作另一台设备。",
            listOf(
                "设备连接" to listOf("扫描与配对设备", "输入配对码", "切换控制端 / 被控端"),
                "同屏与远程操作" to listOf("查看对方手机屏幕", "远程点击与滑动", "返回 / 主页 / 多任务"),
                "救援与连接" to listOf("内屏损坏救援流程", "自动重连", "安全与权限设置")
            )
        ),
        Module(
            "内外屏投射与触控",
            "集中管理内屏画面如何显示在外屏，以及外屏如何操作手机。",
            listOf(
                "画面投射" to listOf("内屏投射到外屏", "无可用内屏时使用外屏"),
                "外屏操作" to listOf("外屏直接触控操作", "外屏显示与触控校准"),
                "触控板" to listOf("外屏作为触控板控制内屏", "点击、拖动与滚动", "手势和灵敏度")
            )
        ),
        Module(
            "屏幕工作模式",
            "选择手机当前使用哪些屏幕，并管理折叠状态下的切换行为。",
            listOf(
                "工作模式" to listOf("双屏工作", "单内屏工作", "单外屏工作"),
                "模式切换" to listOf("根据折叠状态自动切换", "手动切换", "切换行为设置"),
                "显示设置" to listOf("分辨率与显示密度", "刷新率信息", "恢复默认显示设置")
            )
        )
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showHome()
    }

    private fun baseLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(28))
        setBackgroundColor(0xFFF5F6F8.toInt())
    }

    private fun showHome() {
        root = baseLayout()
        root.addView(text("Phone Bridge", 28f, true))
        root.addView(text("简单、直接的折叠屏协作工具", 14f, false).apply {
            setTextColor(0xFF596273.toInt())
            setPadding(0, dp(4), 0, dp(20))
        })
        modules.forEachIndexed { index, module ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(14))
                setBackgroundColor(0xFFFFFFFF.toInt())
                elevation = dp(2).toFloat()
            }
            card.addView(text(module.title, 19f, true))
            card.addView(text(module.summary, 13f, false).apply {
                setTextColor(0xFF596273.toInt())
                setPadding(0, dp(7), 0, dp(10))
            })
            card.addView(Button(this).apply {
                text = "进入"
                isAllCaps = false
                setOnClickListener { showModule(index) }
            })
            root.addView(card, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(14)
            })
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showModule(index: Int) {
        val module = modules[index]
        root = baseLayout()
        root.addView(Button(this).apply {
            text = "← 主菜单"
            isAllCaps = false
            setOnClickListener { showHome() }
        })
        root.addView(text(module.title, 23f, true).apply {
            setPadding(0, dp(14), 0, dp(5))
        })
        root.addView(text(module.summary, 14f, false).apply {
            setTextColor(0xFF596273.toInt())
            setPadding(0, 0, 0, dp(14))
        })

        module.groups.forEach { (groupTitle, actions) ->
            root.addView(text(groupTitle, 16f, true).apply {
                setPadding(0, dp(12), 0, dp(5))
            })
            actions.forEach { action ->
                root.addView(Button(this).apply {
                    text = action
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setOnClickListener { showFeatureStatus(action) }
                }, LinearLayout.LayoutParams(-1, dp(50)).apply {
                    bottomMargin = dp(7)
                })
            }
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showFeatureStatus(feature: String) {
        root.addView(text("$feature\n该功能尚在开发中，完成后会在这里提供具体操作。", 14f, false).apply {
            setTextColor(0xFF8A4B08.toInt())
            setPadding(0, dp(12), 0, dp(4))
        })
    }

    private fun text(value: String, size: Float, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(0xFF172033.toInt())
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
