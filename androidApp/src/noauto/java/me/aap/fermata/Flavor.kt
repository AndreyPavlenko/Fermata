package me.aap.fermata

import me.aap.fermata.addon.Addon
import me.aap.fermata.core.platform.AppUpdater

internal val flavorAddons = emptyList<Addon>()

internal val flavorUpdater: AppUpdater? = null

internal fun AndroidApp.flavorInit() = Unit
