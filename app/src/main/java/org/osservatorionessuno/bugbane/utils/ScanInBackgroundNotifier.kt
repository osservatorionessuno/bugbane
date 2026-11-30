package org.osservatorionessuno.bugbane.utils

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.osservatorionessuno.bugbane.MainActivity
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.cadb.AdbState

/**
 * One notification when the app leaves the foreground while an acquisition runs: with the
 * screen off or another app in front the phone does the work many times slower and can lose
 * the link to doze. It goes away as soon as the app is back.
 */
object ScanInBackgroundNotifier {
    private const val CHANNEL_ID = "scan_in_background"
    private const val NOTIFICATION_ID = 7
    private var started = 0

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (started++ == 0) NotificationManagerCompat.from(app).cancel(NOTIFICATION_ID)
            }
            override fun onActivityStopped(activity: Activity) {
                // A rotation stops and restarts the activity: not a trip to the background.
                if (--started == 0 && !activity.isChangingConfigurations) onBackground(app)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /** The acquisition ended: nothing left to come back for. */
    fun clear(app: Application) = NotificationManagerCompat.from(app).cancel(NOTIFICATION_ID)

    private fun onBackground(app: Application) {
        val state = ViewModelFactory.get(app).adbManager.adbState.value
        if (state != AdbState.ConnectedAcquiring && state != AdbState.Cancelling) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = NotificationManagerCompat.from(app)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, app.getString(R.string.notification_channel_scan_in_background), NotificationManager.IMPORTANCE_HIGH),
        )
        val open = PendingIntent.getActivity(
            app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = app.getString(R.string.scan_in_background_text)
        manager.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_bugbane_zoom)
                .setContentTitle(app.getString(R.string.scan_in_background_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build(),
        )
    }
}
