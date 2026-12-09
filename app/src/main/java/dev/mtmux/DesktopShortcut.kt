package dev.mtmux

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.widget.Toast
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource

internal class DesktopShortcut(private val context: Context) {
    private val manager = context.getSystemService(ShortcutManager::class.java)
    private var publishedDark: Boolean? = null

    val canPin: Boolean get() = manager.isRequestPinShortcutSupported

    fun pin(): Boolean {
        publishedDark = null
        return manager.requestPinShortcut(shortcut(isDark()), null)
    }

    fun sync() {
        val dark = isDark()
        if (publishedDark == dark || manager.pinnedShortcuts.none { it.id == ID }) return
        if (manager.updateShortcuts(listOf(shortcut(dark)))) publishedDark = dark
    }

    private fun isDark(): Boolean {
        val nightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return AppAppearance.saved(context).dark(nightMode == Configuration.UI_MODE_NIGHT_YES)
    }

    private fun shortcut(dark: Boolean): ShortcutInfo {
        val activity = ComponentName(context, MainActivity::class.java)
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return ShortcutInfo.Builder(context, ID)
            .setActivity(activity)
            .setShortLabel(context.getString(R.string.app_name))
            .setIntent(intent)
            .setIcon(Icon.createWithResource(context, if (dark) R.mipmap.ic_launcher_dark else R.mipmap.ic_launcher_light))
            .build()
    }

    private companion object { const val ID = "appearance-launcher" }
}

@Composable
internal fun DesktopShortcutSetting() {
    val context = LocalContext.current
    val shortcut = (context.applicationContext as MtmuxApplication).desktopShortcut
    if (shortcut.canPin) {
        SettingRow(stringResource(R.string.settings_desktop_shortcut), icon = UiSymbol.TERMINAL) {
            TextButton(
                onClick = {
                    if (!shortcut.pin()) {
                        Toast.makeText(context, R.string.settings_desktop_shortcut_failed, Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.testTag("pin-desktop-shortcut")
            ) { Text(stringResource(R.string.settings_desktop_shortcut_add)) }
        }
    }
}
