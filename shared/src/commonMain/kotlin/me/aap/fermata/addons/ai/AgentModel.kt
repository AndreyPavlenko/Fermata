package me.aap.fermata.addons.ai

import kotlinx.serialization.Serializable

@Serializable
enum class ToolPermission {
	Ask,
	Allow,
	Deny
}

/** [updated] is epoch millis. */
@Serializable
data class ChatInfo(val id: String, val title: String, val updated: Long)

/** [messages] has no system message: the prompt is built per request. */
@Serializable
data class Chat(val info: ChatInfo, val messages: List<Message>)

sealed interface AgentState {
	data object Idle : AgentState

	/** [progress] 0-100 while downloading the model, -1 while loading it. */
	data class Loading(val progress: Int) : AgentState

	/** Evaluating the prompt or generating the reply. */
	data object Generating : AgentState

	data class Running(val tool: String) : AgentState

	data class Confirming(val tool: String) : AgentState

	data class Error(val message: String) : AgentState
}

/** Lifecycle of a voice assistant session; [Idle] hides the overlay. */
sealed interface VoiceState {
	data object Idle : VoiceState

	data object Preparing : VoiceState

	data class Listening(val text: String = "") : VoiceState

	/** Waiting for the LLM or tool execution; status comes from [AgentState]. */
	data object Processing : VoiceState

	data class Speaking(val text: String) : VoiceState

	/** Terminal reply or error shown briefly before auto-dismissing. */
	data class Message(val text: String, val error: Boolean = false) : VoiceState
}

/** A [me.aap.fermata.api.Tool.confirm] call waiting for the user. */
data class Confirmation(val tool: String, val arguments: String, val id: String = "")
