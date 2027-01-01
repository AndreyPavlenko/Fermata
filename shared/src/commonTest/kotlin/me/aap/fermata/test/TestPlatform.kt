package me.aap.fermata.test

/**
 * Installs a test platform backed by a fresh temp config/cache dir; prefs and `getPlatform()` require it.
 *
 * Prefs isolation: `appPrefs`/`statePrefs`/`browserPrefs` are lazy globals bound to the dir of the first call,
 * so all tests in one JVM share one store. Tests writing prefs must restore the keys they change in `@AfterTest`
 * and must not rely on defaults another test may have changed.
 */
expect fun installTestPlatform()
