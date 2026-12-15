package com.example.perfmonitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat

object AdbPairingNotificationHelper {

    const val CHANNEL_ID = "perf_monitor_adb_pairing_channel"
    const val NOTIFICATION_ID = 2002

    fun showPairingHelperNotification(context: Context, currentPortHint: String = "") {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ghép nối ADB Không dây",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Mở nhanh Gỡ lỗi không dây và quay lại nhập cổng / mã 6 số"
            }
            manager.createNotificationChannel(channel)
        }

        val openMainIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("focus_adb_pairing", true)
        }
        val openMainPending = PendingIntent.getActivity(
            context,
            101,
            openMainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val devSettingsIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val devSettingsPending = PendingIntent.getActivity(
            context,
            102,
            devSettingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (currentPortHint.isNotEmpty()) {
            "Cổng đang lưu: $currentPortHint • Chạm để mở màn hình nhập Pair Port & Mã 6 số"
        } else {
            "Mở Gỡ lỗi không dây lấy Pair Port + Mã 6 số, rồi chạm thông báo để điền"
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("PerfMonitor • Trợ lý ghép nối ADB")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openMainPending)
            .addAction(0, "Mở Gỡ lỗi không dây", devSettingsPending)
            .addAction(0, "Điền thông tin", openMainPending)
            .build()

        manager.notify(NOTIFICATION_ID, notification)
    }
}
