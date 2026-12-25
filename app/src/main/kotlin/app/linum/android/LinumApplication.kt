package app.linum.android

import android.app.Application
import app.linum.core.storage.ReaderPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Intentionally minimal Application entry point to preserve instant cold start (~50–100 ms).
 * Heavy initialization is strictly forbidden on the main thread during startup.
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
}
