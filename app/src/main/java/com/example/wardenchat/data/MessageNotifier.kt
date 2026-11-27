package com.example.wardenchat.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.wardenchat.MainActivity
import com.example.wardenchat.R

/**
 * Single place that builds and posts message notifications, used both by the
 * background MailboxCheckWorker and by the live mailbox listener while the app is backgrounded.
 */
object MessageNotifier {

    const val NEW_MESSAGE_NOTIFICATION_ID = 1001
    private const val TEST_NOTIFICATION_ID = 1002
    const val EXTRA_SENDER_ID = "senderId"
    private const val TAG = "WardenChat"

    fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    fun showNewMessages(context: Context, count: Int, senderLabel: String, senderId: String?) {
        val text = if (count <= 1) "Yeni mesaj: $senderLabel" else "$count yeni mesajınız var"
        post(
            context = context,
            id = NEW_MESSAGE_NOTIFICATION_ID,
            title = "Warden Chat",
            text = text,
            senderId = senderId
        )
    }

    fun showTest(context: Context) {
        post(
            context = context,
            id = TEST_NOTIFICATION_ID,
            title = "Test",
            text = "Warden Chat bildirimleri çalışıyor",
            senderId = null
        )
    }

    private fun post(context: Context, id: Int, title: String, text: String, senderId: String?) {
        val appContext = context.applicationContext
        if (!hasPermission(appContext)) {
            Log.e(TAG, "POST_NOTIFICATIONS izni verilmemiş, bildirim gösterilemedi")
            return
        }
        ensureChannel(appContext)

        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (senderId != null) putExtra(EXTRA_SENDER_ID, senderId)
        }
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(appContext, AppConstants.NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(appContext).notify(id, notification)
        } catch (e: SecurityException) {
            Log.e(TAG, "Notification SecurityException: ${e.message}", e)
        }
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                AppConstants.NOTIFICATION_CHANNEL_ID,
                AppConstants.NOTIFICATION_CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Gelen yeni mesajlar için arka plan bildirimleri"
            }
            context.getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(channel)
        }
    }
}
