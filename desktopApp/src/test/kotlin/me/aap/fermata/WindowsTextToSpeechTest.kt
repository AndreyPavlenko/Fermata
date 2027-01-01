package me.aap.fermata

import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.aap.fermata.core.platform.installPlatform
import me.aap.fermata.core.service.TtsException

class WindowsTextToSpeechTest {
	private val voices =
		WindowsVoices(
			defaultId = "zira",
			voices =
				listOf(
					WindowsVoice("david", "en-US"),
					WindowsVoice("zira", "en-US"),
					WindowsVoice("hazel", "en-GB"),
					WindowsVoice("katja", "de-DE"),
					WindowsVoice("huihui", "zh-Hans-CN"),
					WindowsVoice("tracy", "zh-Hant-HK")
				)
		)

	@BeforeTest
	fun setup() {
		installPlatform(JVMPlatform)
	}

	private class FakeBackend(
		var data: WindowsVoices = WindowsVoices(null, emptyList()),
		var voicesError: Throwable? = null,
		var onSynthesize: (Long, String, String?, Float) -> ByteArray? = { _, text, _, _ -> text.toByteArray() }
	) : WindowsTtsBackend {
		val stoppedSeq = AtomicLong(0)
		val calls = mutableListOf<Triple<String, String?, Float>>()

		override fun voices(): WindowsVoices {
			voicesError?.let { throw it }
			return data
		}

		override fun synthesize(seq: Long, text: String, voiceId: String?, volume: Float): ByteArray? {
			synchronized(calls) { calls += Triple(text, voiceId, volume) }
			return onSynthesize(seq, text, voiceId, volume)
		}

		override fun stop(seq: Long) {
			stoppedSeq.accumulateAndGet(seq, ::maxOf)
		}
	}

	@Test
	fun selectVoiceMatchesBySpecificityAndDefault() {
		val us = Locale.forLanguageTag("en-US")
		val gb = Locale.forLanguageTag("en-GB")
		assertEquals("zira", selectVoice(voices, null, us))
		assertEquals("zira", selectVoice(voices, "  ", us))
		assertEquals("zira", selectVoice(voices, "en-US", us))
		assertEquals("hazel", selectVoice(voices, "en-GB", us))
		assertEquals("hazel", selectVoice(voices, "en", gb))
		assertEquals("katja", selectVoice(voices, "de_DE", us))
		assertEquals("katja", selectVoice(voices, "de-AT", us))
		assertEquals("huihui", selectVoice(voices, "zh-CN", us))
		assertEquals("tracy", selectVoice(voices, "zh-Hant", us))
	}

	@Test
	fun selectVoiceErrorsOnMissingOrUnsupported() {
		val emptyErr = assertFailsWith<TtsException> { selectVoice(WindowsVoices(null, emptyList()), null) }
		assertEquals(TtsException.INIT, emptyErr.code)
		val langErr = assertFailsWith<TtsException> { selectVoice(voices, "ja-JP") }
		assertEquals(TtsException.LANG_NOT_SUPPORTED, langErr.code)
	}

	@Test
	fun availabilityAndLanguages() = runBlocking {
		val backend = FakeBackend(voices)
		val tts = WindowsTextToSpeech(backend, { _, _ -> })
		try {
			assertTrue(tts.isAvailable)
			assertEquals(setOf("en-US", "en-GB", "de-DE", "zh-Hans-CN", "zh-Hant-HK"), tts.languages())

			backend.data = WindowsVoices(null, emptyList())
			assertFalse(tts.isAvailable)

			backend.voicesError = RuntimeException("COM error")
			assertFalse(tts.isAvailable)
		} finally {
			tts.close()
		}
	}

	@Test
	fun speakResolvesVoiceClampsVolumeAndPlaysWav() = runBlocking {
		val backend = FakeBackend(voices)
		var played: ByteArray? = null
		val tts =
			WindowsTextToSpeech(
				backend,
				play = { wav, register ->
					register {}
					played = wav
				},
				systemLocale = { Locale.forLanguageTag("en-US") }
			)
		try {
			tts.speak("Hallo", locale = "de", volume = 1.5f)
			assertEquals(listOf(Triple<String, String?, Float>("Hallo", "katja", 1f)), backend.calls)
			assertContentEquals("Hallo".toByteArray(), played)

			tts.speak("   ")
			assertEquals(1, backend.calls.size)
		} finally {
			tts.close()
		}
	}

	@Test
	fun newSpeakFlushesActivePlayback() = runBlocking {
		val backend = FakeBackend(voices)
		val playingFirst = CountDownLatch(1)
		val releaseFirst = CountDownLatch(1)
		val stopCount = AtomicInteger(0)
		val played = mutableListOf<String>()
		val tts =
			WindowsTextToSpeech(
				backend,
				play = { wav, register ->
					val label = wav.decodeToString()
					if (label == "first") {
						register {
							stopCount.incrementAndGet()
							releaseFirst.countDown()
						}
						playingFirst.countDown()
						releaseFirst.await(5, TimeUnit.SECONDS)
					} else {
						register {}
						synchronized(played) { played += label }
					}
				}
			)
		try {
			val firstResult = CompletableDeferred<Result<Unit>>()
			val first =
				launch(Dispatchers.Default) {
					firstResult.complete(runCatching { tts.speak("first", "en-US") })
				}
			assertTrue(playingFirst.await(5, TimeUnit.SECONDS))
			tts.speak("second", "en-US")
			first.join()
			assertTrue(firstResult.await().exceptionOrNull() is CancellationException)
			assertEquals(1, stopCount.get())
			assertEquals(listOf("second"), played)
		} finally {
			tts.close()
		}
	}

	@Test
	fun cancellationStopsSynthesisAndPropagatesCancellation() = runBlocking {
		val started = CountDownLatch(1)
		val stopped = CountDownLatch(1)
		val backend =
			FakeBackend(
				voices,
				onSynthesize = { seq, _, _, _ ->
					started.countDown()
					assertTrue(stopped.await(5, TimeUnit.SECONDS))
					null
				}
			)
		val wrapped =
			object : WindowsTtsBackend by backend {
				override fun stop(seq: Long) {
					backend.stop(seq)
					if (seq > 0) stopped.countDown()
				}
			}
		val tts = WindowsTextToSpeech(wrapped, { _, _ -> })
		try {
			var caught: Throwable? = null
			val job =
				launch(Dispatchers.Default) {
					try {
						tts.speak("slow", "en-US")
					} catch (e: Throwable) {
						caught = e
						throw e
					}
				}
			assertTrue(started.await(5, TimeUnit.SECONDS))
			job.cancel()
			job.join()
			assertTrue(caught is CancellationException)
			assertTrue(backend.stoppedSeq.get() >= 1)
		} finally {
			tts.close()
		}
	}

	@Test
	fun synthesisErrorMapsToTtsException() = runBlocking {
		val backend = FakeBackend(voices, onSynthesize = { _, _, _, _ -> throw RuntimeException("WinRT failure") })
		val tts = WindowsTextToSpeech(backend, { _, _ -> })
		try {
			val err = assertFailsWith<TtsException> { tts.speak("hi", "en-US") }
			assertEquals(TtsException.SPEAK_FAILED, err.code)
		} finally {
			tts.close()
		}
	}
}
