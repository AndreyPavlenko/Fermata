package com.google.android.gms.car

interface CarApi {
	fun getCarManager(name: String): Any?
}

class CarNotConnectedException(cause: Exception?) : Exception(cause)

class CarNotSupportedException : Exception {
	constructor() : super()
	constructor(message: String?) : super(message)
	constructor(cause: Exception?) : super(cause)
}

object Version {
	/** The low 15 bits are the SDK version, checked by the host. Bit 0x8000 enables its current callbacks and audio. */
	@JvmStatic
	fun getVersion(): Int = 32772
}
