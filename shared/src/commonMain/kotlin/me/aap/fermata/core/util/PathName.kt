package me.aap.fermata.core.util

fun escapeName(name: String): String = name.replace("%", "%25").replace("/", "%2F")

fun unescapeName(name: String): String = name.replace("%2F", "/").replace("%25", "%")
