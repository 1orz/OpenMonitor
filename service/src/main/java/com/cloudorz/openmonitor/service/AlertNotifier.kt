package com.cloudorz.openmonitor.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.cloudorz.openmonitor.core.data.alert.AlertEvent
import com.cloudorz.openmonitor.core.data.alert.AlertRuleType
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Posts thermal / battery alert notifications on their own high-importance
 * channel. Each rule owns a fixed notification id, so a repeat (after
 * cooldown) replaces the previous one instead of stacking. Rate limiting
 * and hysteresis live in [com.cloudorz.openmonitor.core.data.alert.AlertEvaluator].
 */
internal class AlertNotifier(private val context: Context) {

    companion object {
        // Not "monitor_alerts": FloatMonitorService deletes that legacy id on start.
        const val CHANNEL_ID = "thermal_battery_alerts"
        private const val NOTIFICATION_ID_BASE = 2100
    }

    fun createChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.alert_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.alert_channel_desc)
                setShowBadge(true)
            }
        )
    }

    fun notify(event: AlertEvent) {
        // On 13+ notify() is silently dropped without POST_NOTIFICATIONS.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val (title, text) = content(event)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .apply { launchIntent()?.let { setContentIntent(it) } }
            .build()
        context.getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID_BASE + event.type.ordinal, notification)
    }

    private fun launchIntent(): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun content(e: AlertEvent): Pair<String, String> = when (e.type) {
        AlertRuleType.BATTERY_TEMP -> context.getString(R.string.alert_title_battery_temp) to
            context.getString(R.string.alert_text_battery_temp, e.value.oneDecimal(), e.threshold.whole())
        AlertRuleType.CPU_TEMP -> context.getString(R.string.alert_title_cpu_temp) to
            context.getString(R.string.alert_text_cpu_temp, e.value.oneDecimal(), e.threshold.whole())
        AlertRuleType.CPU_THROTTLED -> context.getString(R.string.alert_title_cpu_throttled) to
            // Truncate: a 99.6 % cap must not read as "100 %".
            context.getString(R.string.alert_text_cpu_throttled, e.value.toInt().toString())
        AlertRuleType.BATTERY_LOW -> context.getString(R.string.alert_title_battery_low) to
            context.getString(R.string.alert_text_battery_low, e.value.whole(), e.threshold.whole())
        AlertRuleType.THERMAL_STATUS -> context.getString(R.string.alert_title_thermal_status) to
            context.getString(R.string.alert_text_thermal_status, thermalLevelLabel(e.value.roundToInt()))
        AlertRuleType.THERMAL_HEADROOM -> context.getString(R.string.alert_title_thermal_headroom) to
            context.getString(R.string.alert_text_thermal_headroom, e.value.whole(), e.threshold.whole())
    }

    private fun thermalLevelLabel(code: Int): String = context.getString(
        when (code) {
            0 -> R.string.alert_thermal_level_none
            1 -> R.string.alert_thermal_level_light
            2 -> R.string.alert_thermal_level_moderate
            3 -> R.string.alert_thermal_level_severe
            4 -> R.string.alert_thermal_level_critical
            5 -> R.string.alert_thermal_level_emergency
            else -> R.string.alert_thermal_level_shutdown
        }
    )

    private fun Double.oneDecimal(): String = String.format(Locale.US, "%.1f", this)
    private fun Double.whole(): String = roundToInt().toString()
}
