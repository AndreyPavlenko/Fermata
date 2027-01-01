package me.aap.fermata.addons.ai

import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.api.AppApi
import me.aap.fermata.api.tool
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.core.service.ServiceProvider
import me.aap.fermata.core.service.Services
import me.aap.fermata.core.service.SpeechToText
import me.aap.fermata.core.service.TextToSpeech
import me.aap.fermata.test.installTestPlatform

@OptIn(ExperimentalCoroutinesApi::class)
class AgentVoiceTest {
	private val handles = mutableListOf<AutoCloseable>()
	private val jobs = mutableListOf<Job>()
	private lateinit var dispatcher: TestDispatcher

	@BeforeTest
	fun setUp() {
		installTestPlatform()
		dispatcher = StandardTestDispatcher()
		Dispatchers.setMain(dispatcher)
	}

	@AfterTest
	fun tearDown() {
		runBlocking {
			jobs.forEach { j ->
				j.cancel()
				// Pump Main tasks while IO coroutines unwind on cancellation.
				while (!j.isCompleted) {
					dispatcher.scheduler.runCurrent()
					Thread.sleep(5)
				}
				j.cancelAndJoin()
			}
		}
		jobs.clear()
		handles.forEach(AutoCloseable::close)
		handles.clear()
		Dispatchers.resetMain()
	}

	/** Pumps [TestScope] and sleeps briefly for [Dispatchers.IO] persistence without advancing virtual time. */
	private fun TestScope.awaitUntil(cond: () -> Boolean) {
		val deadline = System.nanoTime() + 2_000_000_000L
		while (true) {
			runCurrent()
			if (cond() || System.nanoTime() >= deadline) return
			Thread.sleep(5)
		}
	}

	private fun newAgent(
		api: AppApi = AppApi(),
		llm: Llm = fakeLlm { flowOf(LlmEvent.Done(Message(Role.Assistant, "ok"))) },
		prefs: PrefStore = InMemoryPrefStore()
	): Agent {
		val job = Job().also(jobs::add)
		val ctx =
			Proxy.newProxyInstance(AddonContext::class.java.classLoader, arrayOf(AddonContext::class.java)) { _, m, _ ->
				when (m.name) {
					"getCoroutineContext" -> job + dispatcher
					"getApi" -> api
					"getPrefs" -> prefs
					else -> error("Unexpected AddonContext call: ${m.name}")
				}
			} as AddonContext
		return Agent(ctx) { llm }
	}

	private fun registerStt(available: Boolean = true, recognize: () -> Flow<SpeechToText.Result>) {
		val stt =
			object : SpeechToText {
				override val isAvailable = available

				override fun recognize(locale: String?, hints: List<String>) = recognize()

				override fun close() = Unit
			}
		handles += Services.register(SpeechToText, ServiceProvider("test-stt", "Test STT") { stt })
	}

	private fun registerTts(available: Boolean = true, speak: suspend (String) -> Unit) {
		val tts =
			object : TextToSpeech {
				override val isAvailable = available

				override suspend fun speak(text: String, locale: String?, stream: Int, volume: Float) = speak(text)

				override suspend fun languages() = emptySet<String>()

				override fun close() = Unit
			}
		handles += Services.register(TextToSpeech, ServiceProvider("test-tts", "Test TTS") { tts })
	}

	private fun fakeLlm(chat: (List<Message>) -> Flow<LlmEvent>): Llm = object : Llm {
		override val gpu = false

		override fun chat(messages: List<Message>, tools: JsonArray, params: LlmParams) = chat(messages)

		override fun close() = Unit
	}

	@Test
	fun emptyRecognitionReturnsToIdle() = runTest(dispatcher) {
		registerStt { flowOf(SpeechToText.Result.Ready, SpeechToText.Result.Final(emptyList())) }
		val agent = newAgent()
		agent.voice()
		runCurrent()
		assertEquals(VoiceState.Idle, agent.voice.value)
	}

	@Test
	fun sttErrorShowsMessageAndAutoDismisses() = runTest(dispatcher) {
		registerStt { flow { throw IllegalStateException("Mic busy") } }
		val agent = newAgent()
		agent.voice()
		runCurrent()
		assertEquals(VoiceState.Message("Mic busy", error = true), agent.voice.value)
		advanceTimeBy(6_000)
		runCurrent()
		assertEquals(VoiceState.Idle, agent.voice.value)
	}

	@Test
	fun replyWithoutTtsShowsMessageAndAutoDismisses() = runTest(dispatcher) {
		registerStt { flowOf(SpeechToText.Result.Ready, SpeechToText.Result.Final(listOf("hi"))) }
		val agent = newAgent(llm = fakeLlm { flowOf(LlmEvent.Done(Message(Role.Assistant, "Hello!"))) })
		agent.voice()
		awaitUntil { agent.voice.value is VoiceState.Message }
		assertEquals(VoiceState.Message("Hello!", error = false), agent.voice.value)
		advanceTimeBy(6_000)
		runCurrent()
		assertEquals(VoiceState.Idle, agent.voice.value)
	}

	@Test
	fun ttsFailureFallsBackToAutoDismissMessage() = runTest(dispatcher) {
		registerStt { flowOf(SpeechToText.Result.Ready, SpeechToText.Result.Final(listOf("hi"))) }
		registerTts { throw IllegalStateException("TTS broken") }
		val agent = newAgent(llm = fakeLlm { flowOf(LlmEvent.Done(Message(Role.Assistant, "Fallback"))) })
		agent.voice()
		awaitUntil { agent.voice.value is VoiceState.Message }
		assertEquals(VoiceState.Message("Fallback", error = false), agent.voice.value)
		advanceTimeBy(6_000)
		runCurrent()
		assertEquals(VoiceState.Idle, agent.voice.value)
	}

	@Test
	fun ttsSuccessTransitionsSpeakingToIdle() = runTest(dispatcher) {
		val gate = CompletableDeferred<Unit>()
		registerStt { flowOf(SpeechToText.Result.Ready, SpeechToText.Result.Final(listOf("hi"))) }
		registerTts { gate.await() }
		val agent = newAgent(llm = fakeLlm { flowOf(LlmEvent.Done(Message(Role.Assistant, "Spoken"))) })
		agent.voice()
		awaitUntil { agent.voice.value is VoiceState.Speaking }
		assertEquals(VoiceState.Speaking("Spoken"), agent.voice.value)
		gate.complete(Unit)
		runCurrent()
		assertEquals(VoiceState.Idle, agent.voice.value)
	}

	@Test
	fun dismissCancelsInFlightVoiceRequest() = runTest(dispatcher) {
		var cancelled = false
		registerStt { flowOf(SpeechToText.Result.Ready, SpeechToText.Result.Final(listOf("slow"))) }
		val llm =
			fakeLlm {
				flow {
					try {
						awaitCancellation()
					} finally {
						cancelled = true
					}
				}
			}
		val agent = newAgent(llm = llm)
		agent.voice()
		runCurrent()
		assertEquals(VoiceState.Processing, agent.voice.value)
		agent.dismissVoice()
		runCurrent()
		assertTrue(cancelled)
		assertEquals(VoiceState.Idle, agent.voice.value)
		assertEquals(AgentState.Idle, agent.state.value)
	}

	@Test
	fun voiceKeyDuringMessageStartsNewListening() = runTest(dispatcher) {
		var calls = 0
		registerStt {
			calls++
			if (calls == 1) {
				flow { throw IllegalStateException("No speech") }
			} else {
				flow {
					emit(SpeechToText.Result.Ready)
					awaitCancellation()
				}
			}
		}
		val agent = newAgent()
		agent.voice()
		runCurrent()
		assertIs<VoiceState.Message>(agent.voice.value)
		agent.voice()
		runCurrent()
		assertEquals(VoiceState.Listening(), agent.voice.value)
		agent.dismissVoice()
		runCurrent()
		assertEquals(VoiceState.Idle, agent.voice.value)
	}

	@Test
	fun llmFailurePreservesUserMessageAndRetrySucceeds() = runTest(dispatcher) {
		var attempts = 0
		val llm =
			fakeLlm {
				attempts++
				if (attempts == 1) {
					flow { throw IllegalStateException("Network down") }
				} else {
					flowOf(LlmEvent.Done(Message(Role.Assistant, "Recovered")))
				}
			}
		val agent = newAgent(llm = llm)
		agent.send("ping")
		runCurrent()
		assertEquals(AgentState.Error("Network down"), agent.state.value)
		assertEquals(
			listOf("ping"),
			agent.current.value
				?.messages
				?.map(Message::content)
		)

		agent.retry()
		awaitUntil { agent.state.value == AgentState.Idle }
		assertEquals(AgentState.Idle, agent.state.value)
		assertEquals(
			listOf("ping", "Recovered"),
			agent.current.value
				?.messages
				?.map(Message::content)
		)
	}

	@Test
	fun toolConfirmationSetsConfirmingState() = runTest(dispatcher) {
		val api = AppApi()
		handles += api.register(listOf(tool<Unit, String>("danger_op", "Dangerous", confirm = true) { "done" }))
		var round = 0
		val llm =
			fakeLlm {
				round++
				if (round == 1) {
					flowOf(LlmEvent.Done(Message(Role.Assistant, toolCalls = listOf(ToolCall("1", "danger_op", "{}")))))
				} else {
					flowOf(LlmEvent.Done(Message(Role.Assistant, "Denied ok")))
				}
			}
		val agent = newAgent(api = api, llm = llm)
		agent.send("run danger")
		runCurrent()
		assertEquals(AgentState.Confirming("danger_op"), agent.state.value)
		assertNotNull(agent.confirmation.value)
		agent.confirm(false)
		awaitUntil { agent.state.value == AgentState.Idle }
		assertNull(agent.confirmation.value)
		assertEquals(AgentState.Idle, agent.state.value)
		assertEquals(
			"Denied ok",
			agent.current.value
				?.messages
				?.last()
				?.content
		)
	}

	/** "web" is untrusted, "act" is a plain non read-only tool, "danger" needs confirmation. */
	private fun permissionAgent(prefs: PrefStore, runs: MutableList<String>): Agent {
		val api = AppApi()
		handles +=
			api.register(
				listOf(
					tool<Unit, String>("web", "Web", untrusted = true) { "page".also { runs += "web" } },
					tool<Unit, String>("act", "Act") { "acted".also { runs += "act" } },
					tool<Unit, String>("danger", "Danger", confirm = true, untrusted = true) { "done".also { runs += "danger" } }
				)
			)
		var id = 0
		// Each user message calls the comma-separated tools named on its first line (the request appends context), then the reply is "ok".
		val llm =
			fakeLlm { msgs ->
				val last = msgs.last()
				flowOf(
					LlmEvent.Done(
						if (last.role == Role.User) {
							val names = last.content.substringBefore('\n').split(',')
							Message(Role.Assistant, toolCalls = names.map { ToolCall("${++id}", it, "{}") })
						} else {
							Message(Role.Assistant, "ok")
						}
					)
				)
			}
		return newAgent(api, llm, prefs)
	}

	/** Sends [tool] and returns the state once the turn finished or waits for confirmation. */
	private fun TestScope.call(agent: Agent, tool: String): AgentState {
		val size =
			agent.current.value
				?.messages
				?.size ?: 0
		agent.send(tool)
		awaitUntil {
			agent.state.value is AgentState.Confirming ||
				(
					agent.state.value == AgentState.Idle && (
						agent.current.value
							?.messages
							?.size ?: 0
						) >= size + 4
					)
		}
		return agent.state.value
	}

	private fun TestScope.finish(agent: Agent, allow: Boolean, remember: Boolean = false) {
		agent.confirm(allow, remember)
		awaitUntil { agent.state.value == AgentState.Idle }
	}

	@Test
	fun untrustedToolTaintsOnlyLaterCalls() = runTest(dispatcher) {
		val runs = mutableListOf<String>()
		val agent = permissionAgent(InMemoryPrefStore(), runs)
		assertEquals(AgentState.Idle, call(agent, "web"))
		assertEquals(AgentState.Confirming("web"), call(agent, "web"))
		finish(agent, true)
		assertEquals(listOf("web", "web"), runs)
	}

	@Test
	fun deniedUntrustedToolDoesNotTaint() = runTest(dispatcher) {
		val runs = mutableListOf<String>()
		val agent = permissionAgent(InMemoryPrefStore(), runs)
		assertEquals(AgentState.Confirming("danger"), call(agent, "danger"))
		finish(agent, false)
		assertEquals(AgentState.Idle, call(agent, "act"))
		assertEquals(listOf("act"), runs)
	}

	@Test
	fun rememberedAllowSkipsPrompts() = runTest(dispatcher) {
		val prefs = InMemoryPrefStore()
		val runs = mutableListOf<String>()
		val agent = permissionAgent(prefs, runs)
		call(agent, "web")
		assertEquals(AgentState.Confirming("act"), call(agent, "act"))
		finish(agent, allow = true, remember = true)
		assertEquals(mapOf("act" to ToolPermission.Allow), agent.toolPermissions.value)
		assertEquals(AgentState.Idle, call(agent, "act"))

		val other = permissionAgent(prefs, runs)
		assertEquals(mapOf("act" to ToolPermission.Allow), other.toolPermissions.value)
		call(other, "web")
		assertEquals(AgentState.Idle, call(other, "act"))
		assertEquals(listOf("web", "act", "act", "web", "act"), runs)
	}

	@Test
	fun rememberedDenyReturnsDeniedWithoutPrompt() = runTest(dispatcher) {
		val prefs = InMemoryPrefStore()
		val runs = mutableListOf<String>()
		val agent = permissionAgent(prefs, runs)
		call(agent, "danger")
		finish(agent, allow = false, remember = true)
		assertEquals(mapOf("danger" to ToolPermission.Deny), permissionAgent(prefs, runs).toolPermissions.value)
		assertEquals(AgentState.Idle, call(agent, "danger"))
		assertTrue(
			agent.current.value!!
				.messages
				.last { it.role == Role.Tool }
				.content
				.contains("Denied")
		)
		assertTrue(runs.isEmpty())
	}

	@Test
	fun askPermissionRestoresPrompt() = runTest(dispatcher) {
		val prefs = InMemoryPrefStore()
		val agent = permissionAgent(prefs, mutableListOf())
		agent.setToolPermission("danger", ToolPermission.Allow)
		assertEquals(AgentState.Idle, call(agent, "danger"))
		agent.setToolPermission("danger", ToolPermission.Ask)
		assertTrue(agent.toolPermissions.value.isEmpty())
		assertNull(prefs.map["toolPermissions"])
		assertEquals(AgentState.Confirming("danger"), call(agent, "danger"))
		finish(agent, false)
	}

	@Test
	fun untrustedResultTaintsNextCallInSameTurn() = runTest(dispatcher) {
		val runs = mutableListOf<String>()
		val agent = permissionAgent(InMemoryPrefStore(), runs)
		assertEquals(AgentState.Confirming("act"), call(agent, "web,act"))
		assertEquals(listOf("web"), runs)
		finish(agent, true)
		assertEquals(listOf("web", "act"), runs)
	}

	@Test
	fun invalidSavedPermissionsLoadSafely() = runTest(dispatcher) {
		val prefs = InMemoryPrefStore()
		prefs.map["toolPermissions"] = "{not json"
		assertTrue(permissionAgent(prefs, mutableListOf()).toolPermissions.value.isEmpty())
		prefs.map["toolPermissions"] = """{"act":"Allow","web":"Ask"}"""
		assertEquals(mapOf("act" to ToolPermission.Allow), permissionAgent(prefs, mutableListOf()).toolPermissions.value)
	}

	@Test
	fun rememberWithoutPendingConfirmationIsIgnored() = runTest(dispatcher) {
		val prefs = InMemoryPrefStore()
		val agent = permissionAgent(prefs, mutableListOf())
		agent.confirm(true, remember = true)
		assertEquals(AgentState.Confirming("danger"), call(agent, "danger"))
		agent.stop()
		awaitUntil { agent.confirmation.value == null }
		agent.confirm(true, remember = true)
		assertTrue(agent.toolPermissions.value.isEmpty())
		assertNull(prefs.map["toolPermissions"])
	}
}

private class InMemoryPrefStore : PrefStore() {
	val map = HashMap<String, String>()

	override fun <T> get(key: String, deserializer: (String) -> T): T? = map[key]?.let(deserializer)

	override fun <T> set(key: String, value: T?, serializer: (T) -> String) {
		if (value == null) map.remove(key) else map[key] = serializer(value)
	}
}
