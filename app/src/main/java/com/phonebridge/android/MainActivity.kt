package com.phonebridge.android

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Build
import android.view.Gravity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display

/**
 * PhoneBridge deliberately exposes only three top-level destinations.
 * Feature screens expose working Android capabilities and clearly identify
 * operations that still require device/vendor support.
 */
class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private var discovery: LanPeerDiscovery? = null
    private var peerHost: LanPeerHost? = null
    private var peerClient: LanPeerClient? = null
    private var peerStatus: TextView? = null
    private var projectionStatus: TextView? = null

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
                "设备连接" to listOf("扫描局域网设备", "配对与连接说明", "切换控制端 / 被控端"),
                "同屏与远程操作" to listOf("请求屏幕共享授权", "查看已连接设备画面", "开启被控手机远程触控权限", "远程点击与滑动", "返回 / 主页 / 多任务"),
                "救援与连接" to listOf("内屏损坏救援流程", "连接状态与诊断", "安全与权限设置")
            )
        ),
        Module(
            "内外屏投射与触控",
            "集中管理内屏画面如何显示在外屏，以及外屏如何操作手机。",
            listOf(
                "画面投射" to listOf("内屏投射到外屏", "无可用内屏时使用外屏", "显示设备检测"),
                "外屏操作" to listOf("外屏直接触控操作", "外屏显示与触控校准"),
                "触控板" to listOf("外屏作为触控板控制内屏", "点击、拖动与滚动", "手势和灵敏度")
            )
        ),
        Module(
            "屏幕工作模式",
            "选择手机当前使用哪些屏幕，并管理折叠状态下的切换行为。",
            listOf(
                "工作模式" to listOf("双屏工作", "单内屏工作", "单外屏工作"),
                "模式切换" to listOf("根据折叠状态自动切换", "手动切换", "拆除内屏 / 固定折叠设备模式", "切换行为设置"),
                "显示设置" to listOf("分辨率与显示密度", "刷新率信息", "设备能力诊断", "外接显示器桌面")
            )
        )
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val requestedModule = intent.getIntExtra(EXTRA_OPEN_MODULE, -1)
        if (requestedModule in modules.indices) showModule(requestedModule) else showHome()
    }

    override fun onDestroy() {
        discovery?.stop()
        discovery = null
        peerHost?.stop()
        peerHost = null
        peerClient?.close()
        peerClient = null
        super.onDestroy()
    }

    private fun baseLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(28))
        setBackgroundColor(0xFFF5F6F8.toInt())
    }

    private fun showHome() {
        discovery?.stop()
        discovery = null
        peerHost?.stop()
        peerHost = null
        peerClient?.close()
        peerClient = null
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
        discovery?.stop()
        discovery = null
        peerHost?.stop()
        peerHost = null
        peerClient?.close()
        peerClient = null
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
                    setOnClickListener { handleFeature(index, action) }
                }, LinearLayout.LayoutParams(-1, dp(50)).apply {
                    bottomMargin = dp(7)
                })
            }
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun handleFeature(module: Int, feature: String) {
        when {
            feature == "扫描局域网设备" -> showPeerDiscovery()
            feature == "切换控制端 / 被控端" -> showRoleChooser()
            feature == "查看已连接设备画面" || feature == "远程点击与滑动" ||
                feature == "返回 / 主页 / 多任务" ->
                startActivity(Intent(this, ScreenViewerActivity::class.java))
            feature == "安全与权限设置" -> showInformation(
                feature,
                "远程触控需要在被控手机上由用户主动启用 PhoneBridge 无障碍服务；屏幕共享需要每次由被控手机确认 Android 系统授权。两台设备先通过配对密钥完成身份验证，再建立 AES-GCM 加密会话。关闭无障碍服务或停止屏幕采集不会影响手机原有系统操作。"
            )
            feature == "内屏投射到外屏" -> showCoverProjectionChooser()
            feature == "开启被控手机远程触控权限" -> startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            feature == "请求屏幕共享授权" -> requestProjection()
            feature == "连接状态与诊断" || feature == "设备能力诊断" ||
                feature == "显示设备检测" -> showDiagnostics(feature)
            feature == "拆除内屏 / 固定折叠设备模式" -> showFixedFoldedMode()
            feature == "双屏工作" -> openDeviceModeManager("dual")
            feature == "单内屏工作" -> openDeviceModeManager("inner")
            feature == "单外屏工作" -> openDeviceModeManager("cover")
            feature == "根据折叠状态自动切换" -> openDeviceModeManager("auto")
            feature == "手动切换" || feature == "切换行为设置" -> openDeviceModeManager("")
            feature == "外接显示器桌面" -> showExternalDesktopChooser(feature)
            feature == "分辨率与显示密度" || feature == "刷新率信息" -> showDiagnostics(feature)
            feature == "外屏直接触控操作" || feature == "外屏作为触控板控制内屏" ||
                feature == "点击、拖动与滚动" || feature == "外屏显示与触控校准" ->
                startActivity(Intent(this, CoverMirrorActivity::class.java))
            feature == "无可用内屏时使用外屏" -> showCoverScreenSetup()
            feature == "配对与连接说明" -> showInformation(
                feature,
                "两台手机需要安装 PhoneBridge 并连接同一局域网。先在被控端点击“让本机可被发现”，再把配对密钥、IP 和端口输入控制端完成身份验证。连接成功后会建立 AES-GCM 加密会话；被控端本人确认屏幕共享授权后即可传输 H.264 画面，远程点击、滑动和系统导航需要被控端启用 PhoneBridge 无障碍服务。"
            )
            feature == "内屏损坏救援流程" -> showInformation(
                feature,
                "建议先在可操作的手机上完成安装与权限准备，再用局域网发现另一台设备。屏幕采集必须由被控手机本人确认；普通应用不能绕过 Android 的安全授权或保证全局触控注入。"
            )
            module == 1 -> showInformation(feature, externalDisplayExplanation(feature))
            module == 2 -> showInformation(feature, displayModeExplanation(feature))
            else -> showInformation(
                feature,
                "该操作需要后续的安全会话、系统授权或设备厂商接口支持。当前版本不会显示虚假的成功状态。"
            )
        }
    }

    private fun showRoleChooser() {
        root = baseLayout()
        addBackButton()
        root.addView(text("切换控制端 / 被控端", 22f, true))
        root.addView(text(
            "PhoneBridge 不需要固定角色。同一台手机可以作为被控端等待连接，也可以作为控制端连接另一台手机。请选择本机这次要执行的角色。",
            14f, false
        ).apply { setPadding(0, dp(8), 0, dp(14)) })
        root.addView(Button(this).apply {
            text = "本机作为被控端（让另一台手机查看和操作本机）"
            isAllCaps = false
            setOnClickListener { showPeerDiscovery("host") }
        })
        root.addView(Button(this).apply {
            text = "本机作为控制端（连接并操作另一台手机）"
            isAllCaps = false
            setOnClickListener { showPeerDiscovery("client") }
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showPeerDiscovery(roleHint: String? = null) {
        root = baseLayout()
        addBackButton()
        root.addView(text("扫描局域网设备", 22f, true))
        root.addView(text("搜索同一 Wi-Fi / 局域网内正在广播 PhoneBridge 服务的设备。发现设备不等于已完成配对。", 14f, false))
        val initialStatus = when (roleHint) {
            "host" -> "本机角色：被控端。点击“让本机可被发现”启动安全配对服务，再把配对密钥、IP 和端口提供给控制端。"
            "client" -> "本机角色：控制端。点击“开始扫描”发现设备，或手动输入对方 IP、端口和配对密钥连接。"
            else -> "尚未开始扫描"
        }
        peerStatus = text(initialStatus, 14f, false).also { root.addView(it) }
        val pairingCodeView = text("本机配对密钥：尚未生成", 14f, false).apply {
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(pairingCodeView)
        root.addView(Button(this).apply {
            text = "复制本机配对密钥"
            isAllCaps = false
            setOnClickListener {
                val code = peerHost?.pairingCode
                if (code.isNullOrBlank()) {
                    peerStatus?.text = "请先点击“让本机可被发现”生成配对密钥。"
                } else {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("PhoneBridge pairing code", code))
                    peerStatus?.text = "配对密钥已复制，请通过可信方式发送给另一台手机。"
                }
            }
        })
        val addressInput = EditText(this).apply {
            hint = "对方手机 IP 地址"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val portInput = EditText(this).apply {
            hint = "对方端口（扫描结果中显示）"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val codeInput = EditText(this).apply {
            hint = "对方手机显示的 43 位配对密钥"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        root.addView(text("手动配对", 16f, true).apply { setPadding(0, dp(14), 0, dp(4)) })
        root.addView(addressInput)
        root.addView(portInput)
        root.addView(codeInput)
        root.addView(Button(this).apply {
            text = "连接并验证配对密钥"
            isAllCaps = false
            setOnClickListener {
                val address = addressInput.text.toString().trim()
                val port = portInput.text.toString().toIntOrNull()
                val code = codeInput.text.toString().trim()
                if (address.isBlank() || port == null || port !in 1..65535 || code.isBlank()) {
                    peerStatus?.text = "请填写正确的 IP 地址、端口和配对密钥。"
                } else {
                    peerStatus?.text = "正在建立加密身份验证……"
                    peerClient?.close()
                    peerClient = LanPeerClient().also { client ->
                        client.connect(address, port, code) { status ->
                            runOnUiThread { peerStatus?.text = status }
                        }
                    }
                }
            }
        })
        root.addView(Button(this).apply {
            text = "让本机可被发现"
            isAllCaps = false
            setOnClickListener {
                peerHost?.stop()
                peerHost = LanPeerHost(this@MainActivity).also { host ->
                    pairingCodeView.text = "本机配对密钥：\n${host.pairingCode}"
                    host.start { status ->
                        runOnUiThread {
                            peerStatus?.text = "$status\n配对密钥：${host.pairingCode}"
                        }
                    }
                }
                peerStatus?.text = "正在启动本机设备广播……\n配对密钥：${peerHost?.pairingCode}"
            }
        })
        root.addView(Button(this).apply {
            text = "开始扫描"
            isAllCaps = false
            setOnClickListener {
                discovery?.stop()
                discovery = LanPeerDiscovery(this@MainActivity) { peers ->
                    runOnUiThread {
                        val lines = if (peers.isEmpty()) "暂未发现 PhoneBridge 设备。请确认另一台设备已开启服务广播并连接同一局域网。"
                        else peers.joinToString("\n") { "• ${it.name}\n  ${it.host}:${it.port}" }
                        peerStatus?.text = lines
                    }
                }
                peerStatus?.text = "正在扫描……"
                discovery?.start()
            }
        })
        root.addView(Button(this).apply {
            text = "停止扫描 / 广播"
            isAllCaps = false
            setOnClickListener {
                discovery?.stop()
                peerHost?.stop()
                peerHost = null
                peerClient?.close()
                peerClient = null
                pairingCodeView.text = "本机配对密钥：尚未生成"
                peerStatus?.text = "扫描、广播和配对连接已停止"
            }
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun requestProjection() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION)
        showInformation(
            "屏幕共享授权",
            "Android 将显示系统授权窗口。只有用户明确同意后，应用才会启动屏幕采集，并通过已配对的加密会话编码、分块发送 H.264 画面。未配对设备时，采集不会发送给其他设备。"
        )
    }

    @Deprecated("Activity result is retained for compatibility with the current minimal app foundation")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
                    else startService(serviceIntent)
                    projectionStatus?.text = "已获得本次授权，屏幕采集服务正在启动；如有已配对设备，将通过加密会话发送 H.264 画面。"
                } catch (e: Exception) {
                    projectionStatus?.text = "授权已获得，但采集服务启动失败：${e.localizedMessage ?: "系统限制"}"
                }
            } else {
                projectionStatus?.text = "未获得屏幕采集授权。"
            }
        }
    }

    private fun showCoverScreenSetup() {
        root = baseLayout()
        addBackButton()
        root.addView(text("在 Z Flip5 外屏添加 PhoneBridge", 22f, true))
        root.addView(text("优先使用三星 Flex Window 小组件入口。安装 PhoneBridge 后，在外屏进入小组件页面，添加 PhoneBridge 小组件，即可从外屏直接打开双机救援或外屏功能页面。", 15f, false).apply { setPadding(0, dp(10), 0, dp(12)) })
        root.addView(text("如果要从外屏启动完整应用，可尝试以下三星提供的方式：", 15f, true).apply { setPadding(0, 0, 0, dp(8)) })
        root.addView(text("方式一：设置 → 高级功能 → 实验室 → 外屏可用的应用（不同 One UI 版本名称可能不同），启用 PhoneBridge。", 14f, false).apply { setPadding(0, 0, 0, dp(8)) })
        root.addView(text("方式二：安装 Good Lock，在 Life Up → MultiStar → I ♡ Galaxy Foldable → Launcher Widget 中启用启动器，并把 PhoneBridge 加入外屏启动列表。", 14f, false).apply { setPadding(0, 0, 0, dp(8)) })
        root.addView(Button(this).apply {
            text = "选择外屏投射模式"
            isAllCaps = false
            setOnClickListener { showCoverProjectionChooser() }
        })
        root.addView(text("镜像需要 Shizuku 正在运行并已授权。此入口不会代替系统开机画面，也不能保证绕过 One UI 的安全窗口限制；拆除内屏后的完整接管仍需在目标设备上实测。", 13f, false).apply { setPadding(0, dp(8), 0, 0) })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showCoverProjectionChooser() {
        root = baseLayout()
        addBackButton()
        root.addView(text("选择外屏投射模式", 22f, true))
        root.addView(text(
            "把手机原本的主屏工作内容带到 Z Flip 外屏。你可以保留 Android 原生界面，也可以改用 PhoneBridge 桌面。两种模式都需要系统允许目标 Activity / 镜像层显示在 Flex Window 上。",
            14f, false
        ).apply { setPadding(0, dp(8), 0, dp(14)) })

        val coverDisplays = findCoverProjectionDisplays()

        root.addView(text("模式一：原生系统画面", 17f, true))
        root.addView(text(
            "将默认逻辑屏幕（Display 0）的当前画面等比例镜像到外屏，保留原有 Android 系统界面和应用外观。需要 Shizuku 授权；外屏触控通过坐标映射尝试转发到逻辑屏幕。",
            13f, false
        ).apply { setPadding(0, dp(5), 0, dp(8)) })
        root.addView(Button(this).apply {
            text = "启动原生系统画面投射"
            isAllCaps = false
            isEnabled = coverDisplays.isNotEmpty()
            setOnClickListener { startActivity(Intent(this@MainActivity, CoverMirrorActivity::class.java)) }
        })

        root.addView(text("模式二：PhoneBridge DeX 桌面", 17f, true).apply { setPadding(0, dp(18), 0, 0) })
        root.addView(text(
            "在 Flex Window 上直接显示 PhoneBridge 桌面、应用列表和任务栏。桌面按外屏自己的分辨率与密度排版，不把原内屏长条画面拉伸成方形。兼容应用会尝试在外屏启动；是否允许由 One UI 的显示与多窗口策略决定。",
            13f, false
        ).apply { setPadding(0, dp(5), 0, dp(8)) })
        if (coverDisplays.isEmpty()) {
            root.addView(text(
                "目前没有可靠识别到 Flex Window 显示器，因此暂时不能安全地把桌面指定到外屏。请先查看“显示设备检测”；不要把 USB-C 便携屏误选为手机外屏。",
                13f, false
            ).apply { setPadding(0, dp(6), 0, dp(8)) })
        } else {
            coverDisplays.forEach { display ->
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                root.addView(Button(this).apply {
                    text = "在 ${display.name} 启动 DeX 桌面 · ${metrics.widthPixels} × ${metrics.heightPixels}"
                    isAllCaps = false
                    setOnClickListener {
                        val intent = Intent(this@MainActivity, ExternalDesktopActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            val options = ActivityOptions.makeBasic().setLaunchDisplayId(display.displayId)
                            startActivity(intent, options.toBundle())
                        } catch (error: Exception) {
                            showInformation(
                                "外屏 DeX 桌面启动失败",
                                "One UI 未允许 PhoneBridge 在 Flex Window 启动桌面：${error.localizedMessage ?: "系统显示策略限制"}。原生镜像模式仍可单独尝试。"
                            )
                        }
                    }
                })
            }
        }
        root.addView(text(
            "说明：这里的 DeX 是 PhoneBridge 自己的桌面，不是三星原生 DeX。桌面 Activity 可以请求运行在外屏，但 Android / One UI 可能限制第三方应用在该显示器启动，或限制部分应用窗口。原生系统镜像和 DeX 桌面是两条不同路径，可以分别选择。",
            12f, false
        ).apply { setPadding(0, dp(12), 0, 0) })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    /** Prefer named Flex panels; otherwise accept only a compact smaller secondary display. */
    private fun findCoverProjectionDisplays(): List<Display> {
        val manager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val primary = manager.getDisplay(Display.DEFAULT_DISPLAY) ?: return emptyList()
        val primaryMetrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        primary.getRealMetrics(primaryMetrics)
        val primaryArea = primaryMetrics.widthPixels.toLong() * primaryMetrics.heightPixels.toLong()
        return manager.displays.mapNotNull { display ->
            if (display.displayId == Display.DEFAULT_DISPLAY) return@mapNotNull null
            val name = display.name?.lowercase(java.util.Locale.ROOT) ?: ""
            if (name.contains("hdmi") || name.contains("displayport") || name.contains("usb") ||
                name.contains("wireless") || name.contains("cast") || name.contains("external") ||
                name.contains("virtual") || name.contains("overlay")) return@mapNotNull null
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return@mapNotNull null
            val area = metrics.widthPixels.toLong() * metrics.heightPixels.toLong()
            val ratio = maxOf(metrics.widthPixels, metrics.heightPixels).toFloat() /
                minOf(metrics.widthPixels, metrics.heightPixels).toFloat()
            val namedCover = name.contains("cover") || name.contains("flex") || name.contains("sub display")
            val compactSecondary = area < primaryArea && ratio <= 1.45f
            if (namedCover || compactSecondary) display else null
        }.sortedByDescending { display ->
            val name = display.name?.lowercase(java.util.Locale.ROOT) ?: ""
            if (name.contains("cover") || name.contains("flex") || name.contains("sub display")) 2 else 1
        }
    }

    private fun showExternalDesktopChooser(mode: String) {
        root = baseLayout()
        addBackButton()
        root.addView(text("外接显示器桌面", 22f, true))
        root.addView(text(
            "选择系统当前识别到的外接显示器，在该屏启动 PhoneBridge 桌面启动器。桌面提供应用列表和底部任务栏，可把兼容的应用启动到外接屏。此功能是 DeX 风格桌面入口，不是三星原生 DeX；应用窗口形态仍由 One UI / Android 的多窗口策略决定。“单外屏工作”目前只把桌面和新启动应用放到外接屏，不会强制关闭 Android 主显示器。",
            14f, false
        ).apply { setPadding(0, dp(10), 0, dp(12)) })

        val manager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val candidates = manager.displays.filter { isExternalDesktopDisplay(it) }
        if (candidates.isEmpty()) {
            root.addView(text(
                "目前没有检测到可用的外接显示器。请连接支持视频输出的 USB-C 便携屏（通常需要 DP Alt Mode），然后重新检测。USB Host 能力本身不代表 USB-C 视频输出已启用。",
                14f, false
            ).apply { setPadding(0, dp(8), 0, dp(12)) })
        } else {
            candidates.forEach { display ->
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                root.addView(Button(this).apply {
                    text = "${display.name}  ·  ${metrics.widthPixels} × ${metrics.heightPixels}"
                    isAllCaps = false
                    setOnClickListener {
                        val intent = Intent(this@MainActivity, ExternalDesktopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            val options = ActivityOptions.makeBasic().setLaunchDisplayId(display.displayId)
                            startActivity(intent, options.toBundle())
                        } catch (error: Exception) {
                            showInformation("外接屏启动失败", "系统未允许 PhoneBridge 在该显示器启动桌面：${error.localizedMessage ?: "显示器或系统策略限制"}")
                        }
                    }
                }.apply { setPadding(dp(8), dp(8), dp(8), dp(8)) })
            }
        }
        root.addView(Button(this).apply {
            text = "重新检测显示器"
            isAllCaps = false
            setOnClickListener { showExternalDesktopChooser(mode) }
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun isExternalDesktopDisplay(display: Display): Boolean {
        if (display.displayId == Display.DEFAULT_DISPLAY) return false
        val name = display.name?.lowercase(java.util.Locale.ROOT) ?: ""
        if (name.contains("cover") || name.contains("flex") || name.contains("sub display")) return false
        if (name.contains("virtual") || name.contains("overlay")) return false
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return false
        val ratio = maxOf(metrics.widthPixels, metrics.heightPixels).toFloat() /
            minOf(metrics.widthPixels, metrics.heightPixels).toFloat()
        val explicitExternal = name.contains("hdmi") || name.contains("displayport") ||
            name.contains("usb") || name.contains("wireless") || name.contains("cast")
        return explicitExternal || ratio >= 1.45f
    }

    private fun openDeviceModeManager(mode: String) {
        val intent = Intent(this, DeviceModeActivity::class.java)
        if (mode.isNotBlank()) intent.putExtra(DeviceModeActivity.EXTRA_REQUESTED_MODE, mode)
        startActivity(intent)
    }

    private fun showFixedFoldedMode() {
        root = baseLayout()
        addBackButton()
        root.addView(text("拆除内屏 / 固定折叠设备模式", 22f, true))
        root.addView(text("用于已经拆除内屏、折叠后固定粘合的 Galaxy Z Flip5。此设置记录设备实际形态，不会尝试驱动铰链，也不会假设系统已经开放外屏窗口路由。", 14f, false).apply { setPadding(0, dp(10), 0, dp(12)) })
        val prefs = getSharedPreferences("phonebridge_device_profile", MODE_PRIVATE)
        val current = prefs.getBoolean("fixed_folded_no_inner", false)
        root.addView(text(if (current) "当前配置：已启用拆除内屏 / 固定折叠模式" else "当前配置：普通可折叠设备模式", 15f, true).apply { setPadding(0, 0, 0, dp(12)) })
        root.addView(Button(this).apply {
            text = "启用：拆除内屏 / 固定折叠"
            isAllCaps = false
            setOnClickListener { prefs.edit().putBoolean("fixed_folded_no_inner", true).apply(); showFixedFoldedMode() }
        })
        root.addView(Button(this).apply {
            text = "恢复：普通可折叠设备模式"
            isAllCaps = false
            setOnClickListener { prefs.edit().putBoolean("fixed_folded_no_inner", false).apply(); showFixedFoldedMode() }
        })
        root.addView(Button(this).apply {
            text = "启用双屏逻辑并启动外屏接管"
            isAllCaps = false
            setOnClickListener {
                prefs.edit().putBoolean("fixed_folded_no_inner", true).apply()
                startActivity(Intent(this@MainActivity, CoverMirrorActivity::class.java)
                    .putExtra("phonebridge_fixed_folded_no_inner", true))
            }
        })
        root.addView(text("该操作通过 Shizuku 请求 One UI 的 CONCURRENT_INNER_DEFAULT 双屏状态，让主逻辑屏保持活动，再启动外屏镜像。系统状态编号会从设备实际支持列表动态读取；若固件不支持或拒绝，PhoneBridge 不会假报成功。可在外屏镜像侧栏点击“恢复自动折叠”，或重启手机清除临时状态覆盖。此功能仍需在目标机实测。", 13f, false).apply { setPadding(0, dp(14), 0, 0) })
        setContentView(ScrollView(this).apply { addView(root) })
    }
    private fun showDiagnostics(title: String) {
        root = baseLayout()
        addBackButton()
        root.addView(text(title, 22f, true))
        DeviceDiagnostics.snapshot(this).forEach { (name, value) ->
            root.addView(text("$name：$value", 14f, false).apply {
                setPadding(0, dp(8), 0, dp(4))
            })
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showInformation(title: String, message: String) {
        root = baseLayout()
        addBackButton()
        root.addView(text(title, 22f, true).apply { setPadding(0, dp(10), 0, dp(8)) })
        root.addView(text(message, 15f, false))
        if (title == "屏幕共享授权") {
            projectionStatus = text("等待系统授权结果……", 14f, false).apply {
                setPadding(0, dp(12), 0, 0)
            }
            root.addView(projectionStatus)
            root.addView(Button(this).apply {
                text = "停止屏幕采集"
                isAllCaps = false
                setOnClickListener {
                    startService(Intent(this@MainActivity, ScreenCaptureService::class.java).apply {
                        action = ScreenCaptureService.ACTION_STOP
                    })
                    projectionStatus?.text = "已发送停止请求。"
                }
            })
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun addBackButton() {
        root.addView(Button(this).apply {
            text = "← 返回"
            isAllCaps = false
            setOnClickListener { showHome() }
        })
    }

    private fun externalDisplayExplanation(feature: String): String = when (feature) {
        "显示设备检测" -> "正在读取系统可见的显示信息。是否能把内屏内容投射到外屏，取决于手机厂商的显示路由、外接显示接口和系统策略。"
        "手势和灵敏度" -> "当前镜像触控支持按画面比例映射的单指点击、拖动、滑动和长按；相对鼠标指针、独立灵敏度调节和完整多指手势尚未实现。"
        "无可用内屏时使用外屏" -> "这是目标能力，但普通应用无法保证在内屏损坏时接管系统启动界面或自动迁移所有系统窗口；需要结合具体机型验证厂商支持。"
        else -> "此能力需要系统显示路由或厂商专用接口。当前先明确设备限制，不会伪称普通应用已能强制切换显示或注入触控。"
    }

    private fun displayModeExplanation(feature: String): String = when (feature) {
        "根据折叠状态自动切换" -> "选择此模式会清除 PhoneBridge 的临时设备状态覆盖，把折叠与内外屏切换交还 One UI。应用不会伪称能够绕过三星的系统折叠策略。"
        "分辨率与显示密度" -> "当前版本提供只读设备显示诊断。修改系统分辨率 / DPI 通常需要 ADB、系统权限或厂商授权。"
        "刷新率信息" -> "刷新率读取与可选模式检测将按设备公开的 Display.Mode 能力实现；应用不能保证强制设置所有设备的刷新率。"
        else -> "模式入口已归入屏幕工作模式。当前应用可读取部分显示能力，但切换物理显示路由通常需要系统或厂商权限。"
    }

    private fun text(value: String, size: Float, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(0xFF172033.toInt())
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_OPEN_MODULE = "com.phonebridge.android.OPEN_MODULE"
        private const val REQUEST_MEDIA_PROJECTION = 4102
    }
}
