// Copyright 2026, AsteriskMETA contributors
// SPDX-License-Identifier: GPL-3.0

package features.updater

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
import androidx.core.content.pm.PackageInfoCompat
import app.R
import system.AndroidLauncherIcon

/**
 * Reports the result of the update check outside the About page.
 *
 * The About section stays the only place that downloads or installs an update; this notifier
 * only tells the user the outcome and opens that section on tap. The startup check notifies
 * once per available version code, so a dismissed reminder returns only after a newer release
 * appears. A check started from the About page always notifies, including "already current"
 * and failure, because the user explicitly asked for a result.
 */
internal object AppUpdateNotifier {
    const val ActionOpenAbout = "features.updater.action.OPEN_ABOUT"

    private const val ChannelId = "app_updates_v2"
    private const val LegacyChannelId = "app_updates"
    private const val NotificationId = 7
    private const val NotifiedVersionCodeKey = "notified_version_code"
    private const val PreferencesName = "app_updates"

    fun sync(context: Context, manual: Boolean = false) {
        if (!AppUpdater.enabled(context)) return
        when (val state = AppUpdater.state.value) {
            is AppUpdater.Check.Available -> notifyAvailable(context, state.asset, manual)
            AppUpdater.Check.Current -> if (manual) notifyCurrent(context) else clear(context)
            AppUpdater.Check.Failed -> if (manual) notifyFailure(context) else Unit
            else -> Unit
        }
    }

    fun clear(context: Context) {
        context.applicationContext.getSystemService(NotificationManager::class.java)?.cancel(NotificationId)
    }

    private fun notifyAvailable(context: Context, asset: UpdateAsset, manual: Boolean) {
        val appContext = context.applicationContext
        if (!canPost(appContext)) return
        val preferences = preferences(appContext)
        if (!shouldNotify(asset.versionCode, preferences.getLong(NotifiedVersionCodeKey, 0L), manual)) return
        post(
            appContext,
            appContext.getString(R.string.app_update_available, asset.versionName, asset.versionCode),
        )
        if (!manual) {
            preferences.edit().putLong(NotifiedVersionCodeKey, asset.versionCode).apply()
        }
    }

    private fun notifyCurrent(context: Context) {
        val appContext = context.applicationContext
        if (!canPost(appContext)) return
        val text = try {
            val installed = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            appContext.getString(
                R.string.app_update_notification_current,
                installed.versionName.orEmpty(),
                PackageInfoCompat.getLongVersionCode(installed),
            )
        } catch (error: Exception) {
            appContext.getString(R.string.app_update_current)
        }
        post(appContext, text)
    }

    private fun notifyFailure(context: Context) {
        val appContext = context.applicationContext
        if (!canPost(appContext)) return
        post(appContext, appContext.getString(R.string.app_update_check_failed))
    }

    private fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun post(context: Context, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                ChannelId,
                context.getString(R.string.app_update_title),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
        // The v1 channel was IMPORTANCE_DEFAULT and cannot be reconfigured in place; remove it so
        // the notification settings show a single update channel.
        manager.deleteNotificationChannel(LegacyChannelId)
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            AndroidLauncherIcon.launchIntent(context)
                .setAction(ActionOpenAbout)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, ChannelId)
            .setSmallIcon(R.drawable.ic_qs_proxy)
            .setContentTitle(context.getString(R.string.app_update_title))
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        manager.notify(NotificationId, notification)
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PreferencesName, Context.MODE_PRIVATE)
}

/**
 * One notification per available version during startup checks; a newer release notifies again.
 * A manual check always reports its result.
 */
internal fun shouldNotify(
    availableVersionCode: Long,
    notifiedVersionCode: Long,
    force: Boolean = false,
): Boolean = force || availableVersionCode != notifiedVersionCode
