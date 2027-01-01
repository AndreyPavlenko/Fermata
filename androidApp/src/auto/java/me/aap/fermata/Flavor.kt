package me.aap.fermata

import me.aap.fermata.auto.CarLink
import me.aap.fermata.auto.addons.nav.NavAddon
import me.aap.fermata.auto.addons.speedcam.SpeedCamAddon
import me.aap.fermata.auto.install.AutoInstallAddon

internal val flavorAddons = listOf(NavAddon, SpeedCamAddon, AutoInstallAddon)

internal fun AndroidApp.flavorInit() = CarLink.init(this)
