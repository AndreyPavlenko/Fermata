package me.aap.fermata

import me.aap.fermata.auto.CarLink
import me.aap.fermata.auto.addons.nav.NavAddon
import me.aap.fermata.auto.addons.speedcam.SpeedCamAddon
import me.aap.fermata.auto.install.AutoInstallAddon
import me.aap.fermata.auto.install.Updater
import me.aap.fermata.core.platform.AppUpdater

internal val flavorAddons = listOf(NavAddon, SpeedCamAddon, AutoInstallAddon)

internal val flavorUpdater: AppUpdater = Updater

internal fun AndroidApp.flavorInit() = CarLink.init(this)
