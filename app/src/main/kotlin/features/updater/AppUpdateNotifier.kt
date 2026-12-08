// Copyright 2026, AsteriskMETA contributors
// SPDX-License-Identifier: GPL-3.0

package features.updater

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import app.R
import system.AndroidLauncherIcon

/**
 * Reports the result of the startup update check outside the About page.
 *
 * The About section stays the only place that downloads or installs an update; this notifier
 * only tells the user that a fork release is available and opens that section on tap. It posts
 * at most one notification per available version code, so a dismissed reminder returns only
 * after a newer release appears.
 */
internal object AppUpdateNotifier {
    const val ActionOpenAbout = "features.updater.action.OPEN_ABOUT"

    private const val ChannelId = "app_updates"
    private const val NotificationId = 7
    private const val NotifiedVersionCodeKey = "notified_version_code"
    private const val PreferencesName = "app_updates"

    fun sync(context: Context) {
        if (!AppUpdater.enabled(context)) return
        when (val state = AppUpdater.state.value) {
            is AppUpdater.Check.Available -> notifyAvailable(context, state.asset)
            AppUpdater.Check.Current -> clear(context)
            else -> Unit
        }
    }

    fun clear(context: Context) {
        context.applicationContext.getSystemService(NotificationManager::class.java)?.cancel(NotificationId)
    }

    private fun notifyAvailable(context: Context, asset: UpdateAsset) {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val preferences = appContext.getSharedPreferences(PreferencesName, Context.MODE_PRIVATE)
        if (!shouldNotify(asset.versionCode, preferences.getLong(NotifiedVersionCodeKey, 0L))) return
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                ChannelId,
                appContext.getString(R.string.app_update_title),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        val contentIntent = PendingIntent.getActivity(
            appContext,
            0,
            AndroidLauncherIcon.launchIntent(appContext)
                .setAction(ActionOpenAbout)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(appContext, ChannelId)
            .setSmallIcon(R.drawable.ic_qs_proxy)
            .setContentTitle(appContext.getString(R.string.app_update_title))
            .setContentText(
                appContext.getString(
                    R.string.app_update_available,
                    asset.versionName,
                    asset.versionCode,
                ),
            )
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        manager.notify(NotificationId, notification)
        preferences.edit().putLong(NotifiedVersionCodeKey, asset.versionCode).apply()
    }
}

/** One notification per available version; a newer release notifies again. */
internal fun shouldNotify(availableVersionCode: Long, notifiedVersionCode: Long): Boolean =
    availableVersionCode != notifiedVersionCode
