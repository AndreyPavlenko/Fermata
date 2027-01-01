package me.aap.fermata.nav

import kotlinx.serialization.Serializable

@Serializable
data class PlayerRoute(val id: String) : TransientRoute
