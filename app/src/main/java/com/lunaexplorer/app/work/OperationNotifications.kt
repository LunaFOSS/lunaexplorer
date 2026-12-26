package com.lunaexplorer.app.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lunaexplorer.app.MainActivity
import com.lunaexplorer.app.R
import com.lunaexplorer.app.model.OperationProgress

internal class OperationNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val open by lazy {
        val intent = Intent(context, MainActivity::class.java).setAction(ACTION)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    init {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "File operations", NotificationManager.IMPORTANCE_LOW))
    }

    fun update(progress: List<OperationProgress>) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return
        if (!manager.areNotificationsEnabled()) return
        try { manager.notify(ID, build(progress)) } catch (_: SecurityException) { }
    }

    fun build(active: List<OperationProgress>): Notification {
        if (active.size == 1) return build(active.single())
        val lines = active.map { item ->
            listOfNotNull(item.heading, item.percent?.let { "$it%" }, item.remaining).joinToString(" · ")
        }
        return base().setContentTitle("${active.size} operations running")
            .setContentText(lines.first()).setStyle(NotificationCompat.InboxStyle().also { style ->
                lines.forEach { style.addLine(it) }
            }).build()
    }

    fun build(progress: OperationProgress): Notification {
        val percent = progress.percent
        val title = if (percent == null) progress.heading else "${progress.heading} · $percent%"
        val metrics = progress.metrics
        val detail = listOf(metrics, progress.name).filter { it.isNotEmpty() }.joinToString("\n")
        return base()
            .setContentTitle(title)
            .setContentText(metrics.ifEmpty { progress.name })
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setProgress(100, percent ?: 0, percent == null)
            .build()
    }

    private fun base() = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_operation)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "Manage queue", open)

    companion object {
        const val ACTION = "com.lunaexplorer.app.OPEN_OPERATIONS"
        const val ID = 101
        private const val CHANNEL = "file_operations"
    }
}
