package app.linum.android

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import app.linum.core.model.ThemePreference
import app.linum.core.storage.ReaderPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Intentionally minimal Application entry point to preserve instant cold start (~50–100 ms).
 * Heavy initialization is strictly forbidden on the main thread during startup; only the `<= 28 B`
 * theme preference is read synchronously so day/night mode applies before the first Activity frame.
 */
class LinumApplication : Application() {
    /**
     * Process-wide IO scope reserved strictly for durable background flushes (such as flushing
     * local recovery snapshots during `Activity.onStop`) that must survive activity teardown.
     */
    val appIoScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Process-wide atomic preferences store ensuring serialized latest-wins writes across
     * Activity recreations.
     */
    val readerPreferencesStore: ReaderPreferencesStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ReaderPreferencesStore(applicationContext)
    }

    /**
     * Cold-start theme snapshot loaded once in [onCreate] so `MainActivity` avoids repeating the
     * synchronous disk read on launch.
     */
    var initialThemePreference: ThemePreference = ThemePreference.SYSTEM
        private set

    override fun onCreate() {
        super.onCreate()
        val persistedTheme = readerPreferencesStore.loadThemeSyncForColdStart()
        initialThemePreference = persistedTheme
        AppCompatDelegate.setDefaultNightMode(persistedTheme.toAppCompatNightMode())
    }
}

internal fun ThemePreference.toAppCompatNightMode(): Int = when (this) {
    ThemePreference.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    ThemePreference.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
    ThemePreference.DARK -> AppCompatDelegate.MODE_NIGHT_YES
}
