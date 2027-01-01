package me.aap.fermata.core.prefs

import me.aap.fermata.BuildConfig
import me.aap.fermata.core.platform.getPlatform

val appPrefs by lazy {
	FilePrefStore(getPlatform().configDirPath / "${BuildConfig.APP_NAME}.cfg", getPlatform().fileSystem)
}
val statePrefs by lazy { FilePrefStore(getPlatform().cacheDirPath / "state.cfg", getPlatform().fileSystem) }
val browserPrefs by lazy { FilePrefStore(getPlatform().configDirPath / "browser.cfg", getPlatform().fileSystem) }
