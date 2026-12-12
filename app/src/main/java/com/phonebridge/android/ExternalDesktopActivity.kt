package com.phonebridge.android

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.pm.ResolveInfo
import android.hardware.display.DisplayManager
import android.view.Display
import android.util.DisplayMetrics
import android.os.Bundle
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Lightweight DeX-style launcher shell for a real secondary display.
 * App windowing is still controlled by Android / the device manufacturer.
 */
class ExternalDesktopActivity : Activity() {
    private var desktopDisplayId = 0
    private lateinit var status: TextView
    private lateinit var appContainer: LinearLayout
    private var appScroll: ScrollView? = null
    private var displayManager: DisplayManager? = null
    private var listenerRegistered = false
    private var appColumns = 5
    private var desktopDensity = 1f
    private var desktopWidthPixels = 0
    private var desktopHeightPixels = 0
    private var pendingFocusPackage: String? = null
    private var restoredScrollY: Int = 0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            if (displayId == desktopDisplayId) refreshDisplayStatus()
        }

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == desktopDisplayId) stopForMissingDisplay()
        }

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == desktopDisplayId) refreshDisplayStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        desktopDisplayId = if (Build.VERSION.SDK_INT >= 30) display?.displayId ?: 0 else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.displayId
        }
        displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        restoredScrollY = savedInstanceState?.getInt(STATE_SCROLL_Y, 0) ?: 0
        pendingFocusPackage = savedInstanceState?.getString(STATE_FOCUSED_PACKAGE)
        updateDesktopDensity()
        buildDesktop(restoredScrollY)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newDisplayId = if (Build.VERSION.SDK_INT >= 30) display?.displayId ?: 0 else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.displayId
        }
        if (newDisplayId == desktopDisplayId) {
            refreshDisplayStatus()
            return
        }

        // singleTop can deliver a new launch request to an existing desktop instance.
        // Rebind the launcher UI to the display Android actually assigned to this Activity.
        val currentFocusPackage = if (::appContainer.isInitialized) {
            appContainer.findFocus()?.tag as? String
        } else null
        pendingFocusPackage = currentFocusPackage ?: pendingFocusPackage
        restoredScrollY = appScroll?.scrollY ?: restoredScrollY
        desktopDisplayId = newDisplayId
        updateDesktopDensity()
        buildDesktop(restoredScrollY)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        appScroll?.let { outState.putInt(STATE_SCROLL_Y, it.scrollY) }
        val focusedPackage = if (::appContainer.isInitialized) {
            appContainer.findFocus()?.tag as? String
        } else null
        (focusedPackage ?: pendingFocusPackage)?.let { outState.putString(STATE_FOCUSED_PACKAGE, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (!listenerRegistered) {
            displayManager?.registerDisplayListener(displayListener, null)
            listenerRegistered = true
        }
        refreshDisplayStatus()
    }

    override fun onPause() {
        if (listenerRegistered) {
            displayManager?.unregisterDisplayListener(displayListener)
            listenerRegistered = false
        }
        super.onPause()
    }

    private fun refreshDisplayStatus() {
        if (!::status.isInitialized || desktopDisplayId == Display.DEFAULT_DISPLAY) return
        val display = displayManager?.getDisplay(desktopDisplayId)
        if (display == null) {
            stopForMissingDisplay()
            return
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        val previousDensity = desktopDensity
        val previousWidth = desktopWidthPixels
        val previousHeight = desktopHeightPixels
        desktopDensity = (metrics.densityDpi.takeIf { it > 0 } ?: resources.displayMetrics.densityDpi).coerceAtLeast(1) / 160f
        desktopWidthPixels = metrics.widthPixels
        desktopHeightPixels = metrics.heightPixels
        val densityChanged = kotlin.math.abs(previousDensity - desktopDensity) > 0.001f
        val newColumns = calculateAppColumns(metrics.widthPixels, metrics.heightPixels, desktopDensity)
        val columnsChanged = newColumns != appColumns
        appColumns = newColumns
        val dimensionsChanged = previousWidth != metrics.widthPixels || previousHeight != metrics.heightPixels
        val displayStatus = "外接显示器 ID $desktopDisplayId · ${metrics.widthPixels} × ${metrics.heightPixels} · ${display.refreshRate.toInt()}Hz · ${appColumns}列 · DeX 风格桌面（非三星原生 DeX）"
        if ((densityChanged || dimensionsChanged || columnsChanged) && ::status.isInitialized) {
            // Rotation and display-mode changes can alter the usable grid even when
            // density stays constant. Preserve the current list position on rebuild.
            val restoreScrollY = appScroll?.scrollY ?: 0
            buildDesktop(restoreScrollY)
            status.text = displayStatus
            return
        }
        // Refresh-rate-only callbacks do not require re-querying launcher apps.
        status.text = displayStatus
    }

    private fun buildDesktop(restoreScrollY: Int = 0) {
        val currentFocusPackage = if (::appContainer.isInitialized) appContainer.findFocus()?.tag as? String else null
        pendingFocusPackage = currentFocusPackage ?: pendingFocusPackage
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
            setBackgroundColor(0xFF111827.toInt())
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(14))
        }
        header.addView(TextView(this).apply {
            text = "PhoneBridge Desktop"
            textSize = 24f
            setTextColor(0xFFFFFFFF.toInt())
        })
        status = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFCBD5E1.toInt())
            text = if (desktopDisplayId == 0) {
                "当前不在外接显示器上运行，请从屏幕工作模式中选择外接屏。"
            } else {
                "外接显示器 ID $desktopDisplayId · DeX 风格桌面（非三星原生 DeX）"
            }
        }
        header.addView(status)
        root.addView(header)

        appContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(appContainer)
        }
        appScroll = scroll
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val taskbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        addTaskbarButton(taskbar, "桌面") { populateApps() }
        addTaskbarButton(taskbar, "设置") { launchOnDesktop(Intent(Settings.ACTION_SETTINGS)) }
        addTaskbarButton(taskbar, "PhoneBridge") {
            launchOnDesktop(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_MODULE, 2))
        }
        addTaskbarButton(taskbar, "关闭桌面") { finish() }
        root.addView(taskbar, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        populateApps()
        val focusPackage = pendingFocusPackage
        if (restoreScrollY > 0 || focusPackage != null) {
            scroll.post {
                if (restoreScrollY > 0) scroll.scrollTo(0, restoreScrollY)
                if (focusPackage != null) appContainer.findViewWithTag<Button>(focusPackage)?.requestFocus()
                pendingFocusPackage = null
                restoredScrollY = scroll.scrollY
            }
        }
    }

    private fun populateApps() {
        appContainer.removeAllViews()
        if (desktopDisplayId == 0) return
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = try {
            packageManager.queryIntentActivities(launcherIntent, 0)
                .distinctBy { it.activityInfo.packageName }
                .sortedBy {
                    runCatching { it.loadLabel(packageManager).toString() }
                        .getOrDefault(it.activityInfo.packageName).lowercase()
                }
        } catch (error: RuntimeException) {
            status.text = "读取应用列表失败：" + (error.localizedMessage ?: "系统限制")
            return
        }
        if (apps.isEmpty()) {
            appContainer.addView(TextView(this).apply {
                text = "系统没有向 PhoneBridge 开放可列出的启动器应用。"
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 16f
            })
            return
        }
        val columns = appColumns.coerceAtLeast(1)
        apps.chunked(columns).forEach { rowApps ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            rowApps.forEach { app ->
                row.addView(createAppButton(app), LinearLayout.LayoutParams(0, dp(116), 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                })
            }
            repeat(columns - rowApps.size) {
                row.addView(TextView(this), LinearLayout.LayoutParams(0, dp(116), 1f))
            }
            appContainer.addView(row)
        }
    }

    private fun createAppButton(info: ResolveInfo): Button = Button(this).apply {
        val packageName = info.activityInfo.packageName
        tag = packageName
        text = runCatching { info.loadLabel(packageManager) }.getOrElse { packageName.substringAfterLast('.') }
        isAllCaps = false
        gravity = Gravity.CENTER
        textSize = 12f
        compoundDrawablePadding = dp(6)
        runCatching { info.loadIcon(packageManager) }.onSuccess { icon ->
            setCompoundDrawablesWithIntrinsicBounds(null, icon, null, null)
        }
        setOnClickListener { launchPackage(packageName) }
    }

    private fun addTaskbarButton(parent: LinearLayout, label: String, action: () -> Unit) {
        parent.addView(Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(3), 0, dp(3), 0)
        })
    }

    private fun launchPackage(packageName: String) {
        val launch = try {
            packageManager.getLaunchIntentForPackage(packageName)
        } catch (error: RuntimeException) {
            status.text = "读取应用启动入口失败：" + (error.localizedMessage ?: packageName)
            return
        }
        if (launch == null) {
            status.text = "应用没有可用的启动入口：$packageName"
            return
        }
        launchOnDesktop(launch)
    }

    private fun launchOnDesktop(intent: Intent) {
        if (desktopDisplayId == Display.DEFAULT_DISPLAY) {
            status.text = "桌面没有运行在外接显示器上。"
            return
        }
        if (displayManager?.getDisplay(desktopDisplayId) == null) {
            stopForMissingDisplay()
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(desktopDisplayId).toBundle())
        } catch (error: ActivityNotFoundException) {
            status.text = "找不到应用启动页面：" + (error.localizedMessage ?: "未知应用")
        } catch (error: SecurityException) {
            status.text = "系统安全策略阻止启动：" + (error.localizedMessage ?: "设备多窗口策略限制")
        } catch (error: RuntimeException) {
            status.text = "启动失败：" + (error.localizedMessage ?: "系统或应用暂时不可用")
        }
    }

    private fun stopForMissingDisplay() {
        if (::status.isInitialized) {
            status.text = "外接显示器已断开。桌面已停止，重新连接后可从屏幕工作模式启动。"
        }
        if (!isFinishing) finish()
    }

    private fun updateDesktopDensity() {
        if (desktopDisplayId == Display.DEFAULT_DISPLAY) {
            desktopDensity = resources.displayMetrics.density
            return
        }
        val target = displayManager?.getDisplay(desktopDisplayId) ?: return
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        target.getRealMetrics(metrics)
        desktopDensity = (metrics.densityDpi.takeIf { it > 0 } ?: resources.displayMetrics.densityDpi).coerceAtLeast(1) / 160f
        desktopWidthPixels = metrics.widthPixels
        desktopHeightPixels = metrics.heightPixels
        appColumns = calculateAppColumns(metrics.widthPixels, metrics.heightPixels, desktopDensity)
    }

    /**
     * Use fewer columns on compact cover panels so app tiles remain large enough
     * for touch. Wider portrait displays and landscape monitors scale up gradually.
     */
    private fun calculateAppColumns(widthPixels: Int, heightPixels: Int, density: Float): Int =
        DesktopGridPolicy.calculateAppColumns(widthPixels, heightPixels, density)

    /** All launcher dimensions must use the target display density, not the host activity density. */
    private fun dp(value: Int): Int = (value * desktopDensity).toInt()

    private companion object {
        const val STATE_SCROLL_Y = "phonebridge.desktop.scroll_y"
        const val STATE_FOCUSED_PACKAGE = "phonebridge.desktop.focused_package"
    }
}
