package app.linum.android

import android.app.Application

/**
 * Intentionally minimal Application entry point to preserve instant cold start (~50-100 ms).
 * Heavy initialization is strictly forbidden on the main thread during startup.
 */
class LinumApplication : Application()
