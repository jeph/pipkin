package io.jeph.pipkin.updates

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import io.jeph.pipkin.R

internal class UpdateNotice(private val context: Context) {
  private val manager = context.getSystemService(NotificationManager::class.java)
  private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

  fun cancel() = manager.cancel(CHANNEL, 0)

  fun show(release: GitHubRelease) {
    if (!manager.areNotificationsEnabled() || prefs.getInt("notified", 0) == release.code) return
    manager.createNotificationChannel(
      NotificationChannel(
        CHANNEL,
        context.getString(R.string.apk_update_channel),
        NotificationManager.IMPORTANCE_DEFAULT,
      ),
    )
    val open = Intent(context, UpdateActivity::class.java)
      .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val notification = Notification.Builder(context, CHANNEL)
      .setSmallIcon(R.drawable.ic_launcher_foreground)
      .setContentTitle(context.getString(R.string.apk_update_title, release.version))
      .setContentText(context.getString(R.string.apk_update_message))
      .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE))
      .setAutoCancel(true)
      .build()
    manager.notify(CHANNEL, 0, notification)
    prefs.edit { putInt("notified", release.code) }
  }

  private companion object {
    const val CHANNEL = "updates"
  }
}
