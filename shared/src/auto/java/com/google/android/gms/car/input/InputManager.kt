package com.google.android.gms.car.input

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

interface CarEditable {
	fun onCreateInputConnection(info: EditorInfo): InputConnection?

	fun setCarEditableListener(listener: CarEditableListener?) = Unit

	fun setInputEnabled(enabled: Boolean) = Unit
}

interface CarEditableListener

interface InputManager {
	val isInputActive: Boolean

	fun startInput(editable: CarEditable)

	fun stopInput()
}
