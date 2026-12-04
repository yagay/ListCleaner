package com.yagay.ListCleaner.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.yagay.ListCleaner.R

/** Component state is the source of truth, not a separate preference or Hook rule. */
internal object LauncherIconVisibility {
    private fun alias(context: Context) =
        ComponentName(context.packageName, context.packageName + ".LauncherEntry")

    private fun settingsEntry(context: Context) =
        ComponentName(context.packageName, MainActivity::class.java.name)

    fun isHidden(context: Context): Boolean = when (
        context.packageManager.getComponentEnabledSetting(alias(context))
    ) {
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> true
        else -> false
    }

    @Suppress("DEPRECATION")
    fun hasSettingsEntry(context: Context): Boolean {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory("de.robv.android.xposed.category.MODULE_SETTINGS")
            .setPackage(context.packageName)
        return context.packageManager.queryIntentActivities(intent, 0).any { entry ->
            entry.activityInfo?.let { it.exported && it.enabled &&
                it.packageName == context.packageName &&
                it.name == settingsEntry(context).className } == true
        }
    }

    fun setHidden(context: Context, hidden: Boolean): Boolean = runCatching {
        if (hidden && !hasSettingsEntry(context)) return false
        context.packageManager.setComponentEnabledSetting(
            alias(context),
            if (hidden) PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            PackageManager.DONT_KILL_APP
        )
        isHidden(context) == hidden
    }.onFailure {
        Log.w("ListCleaner.LauncherIcon", "LAUNCHER_ALIAS_UPDATE_FAILED", it)
    }.getOrDefault(false)
}

@Composable
internal fun LauncherIconSettings() {
    val context = LocalContext.current
    var hidden by remember { mutableStateOf(LauncherIconVisibility.isHidden(context)) }
    var confirm by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    LifecycleResumeEffect(context) {
        hidden = LauncherIconVisibility.isHidden(context)
        onPauseOrDispose { }
    }
    SettingsSwitchRow(
        title = stringResource(R.string.lc_hide_launcher_icon),
        supportingText = stringResource(R.string.lc_hide_launcher_icon_help),
        checked = hidden,
        onCheckedChange = { value ->
            error = false
            if (value) confirm = true
            else {
                error = !LauncherIconVisibility.setHidden(context, false)
                hidden = LauncherIconVisibility.isHidden(context)
            }
        }
    )
    if (error) SettingsHint(stringResource(R.string.lc_hide_launcher_icon_error), warning = true)
    if (confirm) {
        SettingsFlatDialog(
            onDismissRequest = { confirm = false },
            title = { AdaptiveText(stringResource(R.string.lc_hide_launcher_icon)) },
            text = { AdaptiveText(stringResource(R.string.lc_hide_launcher_icon_confirm)) },
            confirmButton = {
                AdaptiveTextButton(onClick = {
                    confirm = false
                    error = !LauncherIconVisibility.setHidden(context, true)
                    hidden = LauncherIconVisibility.isHidden(context)
                }) { AdaptiveText(stringResource(R.string.common_ok)) }
            },
            dismissButton = {
                AdaptiveTextButton(onClick = { confirm = false }) {
                    AdaptiveText(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}
