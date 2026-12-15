// Copyright 2026, AsteriskNG contributors
// SPDX-License-Identifier: GPL-3.0

package features.updater

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.LocalAppServices
import app.R
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import ui.clipboard.setPlainText
import ui.components.WarningConfirmDialog

@Composable
internal fun AppUpdateSection() {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    if (!AppUpdater.enabled(activity)) return
    CompositionLocalProvider(LocalActivityResultRegistryOwner provides activity) {
        AppUpdateControls(activity)
    }
}

@Composable
private fun AppUpdateControls(activity: ComponentActivity) {
    val state by AppUpdater.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val tipNotifier = LocalAppServices.current.tipNotifier
    val copiedMessage = stringResource(R.string.common_copied)
    var downloading by remember { mutableStateOf(false) }
    var awaitingPermission by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<UpdateAsset?>(null) }
    var downloadedName by rememberSaveable { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<Int?>(null) }
    val context = activity.applicationContext
    var mirrorEnabled by rememberSaveable { mutableStateOf(UpdateMirror.isEnabled(context)) }
    val asset = (state as? AppUpdater.Check.Available)?.asset
    val apk = downloadedName?.takeIf { it == asset?.name }?.let {
        File(activity.cacheDir, "updates/$it").takeIf(File::isFile)
    }

    fun install(file: File) {
        try {
            AppUpdater.install(activity, file)
        } catch (error: Exception) {
            android.util.Log.w("AppUpdater", "Could not launch package installer", error)
            message = R.string.app_update_install_failed
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        awaitingPermission = false
        if (activity.packageManager.canRequestPackageInstalls()) {
            apk?.let(::install)
        } else {
            message = R.string.app_update_permission_needed
        }
    }

    fun requestInstall(file: File) {
        message = null
        if (activity.packageManager.canRequestPackageInstalls()) {
            install(file)
        } else {
            try {
                awaitingPermission = true
                permissionLauncher.launch(AppUpdater.permissionSettings(activity))
            } catch (error: Exception) {
                android.util.Log.w("AppUpdater", "Could not open install permission settings", error)
                awaitingPermission = false
                message = R.string.app_update_install_failed
            }
        }
    }

    val summary = message?.let { stringResource(it) } ?: when {
        downloading -> stringResource(R.string.app_update_downloading)
        state is AppUpdater.Check.Checking -> stringResource(R.string.app_update_checking)
        asset != null -> stringResource(R.string.app_update_available, asset.versionName, asset.versionCode)
        state is AppUpdater.Check.Current -> stringResource(R.string.app_update_current)
        state is AppUpdater.Check.Failed -> stringResource(R.string.app_update_check_failed)
        else -> null
    }
    val busy = downloading || awaitingPermission || state is AppUpdater.Check.Checking
    SmallTitle(text = stringResource(R.string.app_update_title))
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
        ArrowPreference(
            title = stringResource(R.string.app_update_check),
            summary = summary,
            enabled = !busy,
            onClick = {
                message = null
                scope.launch {
                    AppUpdater.check(activity.applicationContext, manual = true)
                    AppUpdateNotifier.sync(activity.applicationContext, manual = true)
                }
            },
        )
        SwitchPreference(
            title = stringResource(R.string.app_update_mirror),
            summary = stringResource(R.string.app_update_mirror_summary),
            checked = mirrorEnabled,
            onCheckedChange = {
                UpdateMirror.setEnabled(context, it)
                mirrorEnabled = it
            },
        )
        if (asset != null) {
            ArrowPreference(
                title = stringResource(if (apk == null) R.string.app_update_download else R.string.app_update_install),
                enabled = !busy,
                onClick = { if (apk == null) confirm = asset else requestInstall(apk) },
            )
            ArrowPreference(
                title = stringResource(R.string.app_update_copy_link),
                onClick = {
                    scope.launch {
                        clipboard.setPlainText(asset.url)
                        tipNotifier.show(copiedMessage)
                    }
                },
            )
        }
    }
    confirm?.let { update ->
        WarningConfirmDialog(
            show = true,
            title = stringResource(R.string.app_update_available, update.versionName, update.versionCode),
            summary = stringResource(R.string.app_update_confirm),
            dismissText = stringResource(R.string.common_cancel),
            confirmText = stringResource(R.string.app_update_download),
            onDismissRequest = { confirm = null },
            onConfirm = {
                confirm = null
                message = null
                downloading = true
                scope.launch {
                    val file = try {
                        AppUpdater.download(activity.applicationContext, update)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        android.util.Log.w("AppUpdater", "Update download failed", error)
                        message = R.string.app_update_download_failed
                        null
                    } finally {
                        downloading = false
                    }
                    if (file != null) {
                        downloadedName = file.name
                        requestInstall(file)
                    }
                }
            },
        )
    }
}
