package me.aap.fermata.download

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import me.aap.fermata.media.Cue
import me.aap.fermata.media.toSrt
import me.aap.fermata.player.GstPlayer
import me.aap.fermata.player.subtitles.LLM_MODELS
import me.aap.fermata.player.subtitles.translatorEngine
import me.aap.fermata.player.subtitles.translatorModels
import me.aap.fermata.test.installTestPlatform
import org.junit.Assume.assumeNoException

class DownloaderTest {
	private class Call(val texts: List<String>, val tgt: String, val before: List<Pair<String, String>>)

	private val dir = createTempDirectory("fermata-dl-test").toFile()
	private val burned = mutableListOf<List<String>>()
	private val calls = mutableListOf<Call>()
	private var srt = "1\n00:00:01,000 --> 00:00:02,000\nHallo\n"

	@BeforeTest
	fun setUp() {
		try {
			GstPlayer.preload()
		} catch (e: LinkageError) {
			assumeNoException(e)
		}
		installTestPlatform()
		installDownloadEngine(
			object : DownloadEngine {
				override suspend fun probe(url: String, headers: Map<String, String>) = error("unused")

				override suspend fun remux(
					url: String,
					headers: Map<String, String>,
					streams: List<StreamDesc>,
					mkv: String,
					subFile: (StreamDesc) -> String,
					stop: Job,
					onProgress: (Int, Long) -> Unit
				) {
					File(mkv).writeText("mkv")
					streams.filter { it.text }.forEach { File(subFile(it)).writeText(srt) }
				}

				override suspend fun transcribe(
					file: String,
					modelPath: String,
					vadModelPath: String,
					lang: String,
					useGpu: Boolean,
					onProgress: (Int) -> Unit
				): List<Cue> = error("unused")

				override suspend fun translate(
					translator: String,
					modelsDir: String,
					texts: List<String>,
					src: String,
					tgt: String,
					before: List<Pair<String, String>>
				): List<String> {
					calls += Call(texts, tgt, before)
					return texts.map { "$tgt $it" }
				}

				override suspend fun burn(file: String, subs: List<String>, scale: Int, out: String, onProgress: (Int) -> Unit) {
					burned += subs
					File(out).writeText("burned")
				}
			}
		)
	}

	@AfterTest
	fun tearDown() {
		dir.deleteRecursively()
	}

	/** Downloads a video with [srt] subtitles in [lang]; returns the final state. */
	private suspend fun download(
		name: String,
		lang: String,
		translate: List<String>,
		burn: Boolean = false
	): DownloadState {
		val streams =
			listOf(StreamDesc("v", StreamKind.Video), StreamDesc("s", StreamKind.Subtitle, lang = lang, text = true))
		val task =
			Downloader.start(
				DownloadSpec(
					DownloadSource("http://test/video.m3u8", name),
					StreamInfo(streams),
					dir.absolutePath,
					name,
					setOf("v", "s"),
					translate = translate,
					burn = burn
				)
			)
		task.job.join()
		Downloader.remove(task)
		return task.state.value
	}

	@Test
	fun normalizesSubtitleSourceLanguageBeforeTranslateAndBurn() = runTest {
		val done = download("clip", "deu", listOf("de"), burn = true)
		assertEquals(DownloadPhase.Done, done.phase)
		assertNull(done.error)
		assertEquals(1, burned.size)

		val unknown = download("clip2", "und", listOf("ru"))
		assertEquals(DownloadPhase.Done, unknown.phase)
		assertEquals("Unknown subtitles language", unknown.error)
		assertEquals(0, calls.size)
	}

	@Test
	fun passesPrecedingLinesToNextChunk() = runTest {
		srt = (0 until 40).map { Cue(it * 1000L, it * 1000L + 900, "s$it") }.toSrt()
		// An existing model file is not downloaded.
		val model = File(translatorModels.path(LLM_MODELS.first { it.id == translatorEngine().id }.file).toString())
		model.parentFile.mkdirs()
		model.createNewFile()
		try {
			assertNull(download("clip", "deu", listOf("ru", "en")).error)
		} finally {
			model.delete()
		}
		assertEquals(listOf("ru", "ru", "en", "en"), calls.map { it.tgt })
		assertEquals(listOf(32, 8, 32, 8), calls.map { it.texts.size })
		val before = { tgt: String -> (26..31).map { "s$it" to "$tgt s$it" } }
		assertEquals(listOf(emptyList(), before("ru"), emptyList(), before("en")), calls.map { it.before })
	}
}
