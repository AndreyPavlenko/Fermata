package me.aap.fermata.core.util

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.StateObject
import androidx.compose.runtime.snapshots.StateRecord
import androidx.compose.runtime.snapshots.readable
import androidx.compose.runtime.snapshots.writable
import kotlin.reflect.KProperty

abstract class MutableStateObject<T> :
	MutableState<T>,
	StateObject {
	protected abstract fun get(): T

	protected abstract fun set(value: T)

	override var value: T
		get() {
			record.readable(this)
			return get()
		}
		set(value) {
			record.writable(this) {
				set(value)
			}
		}

	override fun component1() = value

	override fun component2(): (T) -> Unit = { v -> value = v }

	open operator fun provideDelegate(thisRef: Any?, prop: KProperty<*>): MutableStateObject<T> = this

	operator fun getValue(thisRef: Any?, property: KProperty<*>): T = value

	operator fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
		this.value = value
	}

	private var record: Record = Record()

	override val firstStateRecord: StateRecord
		get() = record

	override fun prependStateRecord(value: StateRecord) {
		record = value as Record
	}
}

private class Record : StateRecord() {
	override fun assign(value: StateRecord) {}

	override fun create(): StateRecord = Record()
}
