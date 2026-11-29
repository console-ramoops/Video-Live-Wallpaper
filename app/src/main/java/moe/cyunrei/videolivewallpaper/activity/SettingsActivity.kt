@file:Suppress("DEPRECATION")

package moe.cyunrei.videolivewallpaper.activity

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Bundle
import android.preference.Preference.OnPreferenceChangeListener
import android.preference.PreferenceActivity
import android.preference.SwitchPreference
import moe.cyunrei.videolivewallpaper.R
import moe.cyunrei.videolivewallpaper.service.VideoLiveWallpaperService
import moe.cyunrei.videolivewallpaper.utils.WallpaperSettings

class SettingsActivity : PreferenceActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        addPreferencesFromResource(R.xml.settings)

        val soundPreference =
            findPreference(resources.getString(R.string.preference_play_video_with_sound)) as SwitchPreference
        soundPreference.isChecked = WallpaperSettings.isSoundEnabled(this)
        soundPreference.onPreferenceChangeListener =
            OnPreferenceChangeListener { _, newValue ->
                WallpaperSettings.setSoundEnabled(this, newValue as Boolean)
                VideoLiveWallpaperService.notifySettingsChanged(applicationContext)
                true
            }

        val loopPreference =
            findPreference(resources.getString(R.string.preference_loop_video)) as SwitchPreference
        loopPreference.isChecked = WallpaperSettings.isLoopingEnabled(this)
        loopPreference.onPreferenceChangeListener =
            OnPreferenceChangeListener { _, newValue ->
                WallpaperSettings.setLoopingEnabled(this, newValue as Boolean)
                VideoLiveWallpaperService.notifySettingsChanged(applicationContext)
                true
            }

        val hideIconPreference =
            findPreference(resources.getString(R.string.preference_hide_icon_from_launcher)) as SwitchPreference
        val packageManager = packageManager
        val mainComponent = ComponentName(this, MainActivity::class.java)
        val launcherAlias = ComponentName(this, LAUNCHER_ALIAS_CLASS)

        // Older versions disabled MainActivity itself, which also broke the
        // wallpaper settings shortcut. Migrate that state onto LauncherAlias.
        if (packageManager.getComponentEnabledSetting(mainComponent) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        ) {
            packageManager.setComponentEnabledSetting(
                mainComponent,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
            packageManager.setComponentEnabledSetting(
                launcherAlias,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
        }

        val iconHidden = packageManager.getComponentEnabledSetting(launcherAlias) ==
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        hideIconPreference.isChecked = iconHidden
        hideIconPreference.onPreferenceChangeListener =
            OnPreferenceChangeListener { _, newValue ->
                packageManager.setComponentEnabledSetting(
                    launcherAlias,
                    if (newValue as Boolean) {
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    } else {
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    },
                    PackageManager.DONT_KILL_APP
                )
                true
            }
    }

    companion object {
        private const val LAUNCHER_ALIAS_CLASS =
            "moe.cyunrei.videolivewallpaper.activity.LauncherAlias"
    }
}
