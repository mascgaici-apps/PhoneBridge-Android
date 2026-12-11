package com.phonebridge.android

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * A native Flex Window widget entry point for Galaxy Z Flip5.
 * It opens the relevant PhoneBridge module; it does not claim that remote
 * control or display routing is available until those services are implemented.
 */
class FlexWindowWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        appWidgetIds.forEach { widgetId ->
            val views = RemoteViews(context.packageName, R.layout.widget_flex_window)
            views.setOnClickPendingIntent(
                R.id.widget_dual_control,
                modulePendingIntent(context, 0, widgetId * 10 + 1)
            )
            views.setOnClickPendingIntent(
                R.id.widget_cover_mode,
                modulePendingIntent(context, 1, widgetId * 10 + 2)
            )
            manager.updateAppWidget(widgetId, views)
        }
    }

    private fun modulePendingIntent(context: Context, module: Int, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_MODULE, module)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
