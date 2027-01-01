package me.aap.fermata.download.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.EntryProviderScope
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.addons_name
import fermata.shared.generated.resources.addons_remove
import fermata.shared.generated.resources.download
import fermata.shared.generated.resources.download_audio
import fermata.shared.generated.resources.download_burn
import fermata.shared.generated.resources.download_dir
import fermata.shared.generated.resources.download_dir_none
import fermata.shared.generated.resources.download_generate
import fermata.shared.generated.resources.download_limit
import fermata.shared.generated.resources.download_live
import fermata.shared.generated.resources.download_phase_burning
import fermata.shared.generated.resources.download_phase_cancelled
import fermata.shared.generated.resources.download_phase_done
import fermata.shared.generated.resources.download_phase_downloading
import fermata.shared.generated.resources.download_phase_failed
import fermata.shared.generated.resources.download_phase_recognizing
import fermata.shared.generated.resources.download_phase_translating
import fermata.shared.generated.resources.downloads
import fermata.shared.generated.resources.downloads_empty
import fermata.shared.generated.resources.felex_dir_not_writable
import fermata.shared.generated.resources.module_video
import fermata.shared.generated.resources.nav_back
import fermata.shared.generated.resources.nav_cancel
import fermata.shared.generated.resources.player_stop
import fermata.shared.generated.resources.player_sub_auto
import fermata.shared.generated.resources.player_sub_translate
import fermata.shared.generated.resources.player_subtitles
import kotlin.random.Random
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.core.fs.Vfs
import me.aap.fermata.core.fs.writeBytes
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.prefs.global
import me.aap.fermata.core.util.formatLocal
import me.aap.fermata.download.DownloadPhase
import me.aap.fermata.download.DownloadSource
import me.aap.fermata.download.DownloadSpec
import me.aap.fermata.download.Downloader
import me.aap.fermata.download.StreamDesc
import me.aap.fermata.download.StreamInfo
import me.aap.fermata.download.StreamKind
import me.aap.fermata.media.formatDuration
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.player.subtitles.SubtitlesLangs
import me.aap.fermata.player.subtitles.activeSubtitlePrefs
import me.aap.fermata.player.subtitles.languageDisplayName
import me.aap.fermata.player.subtitles.resolveWhisperLang
import me.aap.fermata.player.subtitles.systemLanguage
import me.aap.fermata.player.subtitles.translateLangs
import me.aap.fermata.ui.component.ActionBar
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.FolderPickerRoute
import me.aap.fermata.ui.component.FolderPickerScreen
import me.aap.fermata.ui.component.PrimaryAction
import me.aap.fermata.ui.component.SecondaryAction
import me.aap.fermata.ui.component.errorMessage
import org.jetbrains.compose.resources.stringResource

@Serializable
data class DownloadRoute(val source: DownloadSource) : Route

@Serializable
data object DownloadsRoute : Route

/** In-app folder picker of any file system. */
@Serializable
data class DownloadDirRoute(val path: String? = null) : Route

fun PolymorphicModuleBuilder<Route>.downloadRoutes() {
	subclass(DownloadRoute::class, DownloadRoute.serializer())
	subclass(DownloadsRoute::class, DownloadsRoute.serializer())
	subclass(DownloadDirRoute::class, DownloadDirRoute.serializer())
}

var downloadDir by appPrefs("")

/** Outlives the screens: the analysis runs on and the picker is popped on confirm. */
private val scope = MainScope()
private var notWritable by mutableStateOf(false)

/** The analysis and the selection of a [DownloadRoute] entry, kept across the folder picker round trip. */
private class Draft(val key: Long, val source: DownloadSource) {
	var info by mutableStateOf<Result<StreamInfo>?>(null)
	var name by mutableStateOf(source.title)

	/** Live recording time, minutes. */
	var minutes by mutableStateOf("")

	/** Selected [StreamDesc.id]s of all kinds. */
	val streams = mutableStateListOf<String>()
	var generate by mutableStateOf(false)
	var lang by mutableStateOf(resolveWhisperLang("", SubtitlesLangs.global.activeSubtitlePrefs()))
	val translate = mutableStateListOf<String>()
	var burn by mutableStateOf(false)
	val job =
		scope.launch(start = CoroutineStart.LAZY) {
			info =
				runCatching { Downloader.analyze(source) }.also { ensureActive() }.onSuccess { i ->
					val now = Clock.System.now().toEpochMilliseconds()
					if (i.live) name += " " + formatLocal(now, "yyyy-MM-dd HH.mm.ss")
					minutes = "${if (source.endMs > now) (source.endMs - now + 59_999) / 60_000 else 120}"
					i.streams
						.filter { it.kind == StreamKind.Video }
						.maxWithOrNull(compareBy({ it.width * it.height }, { it.bitrate }))
						?.let { streams += it.id }
					streams += i.streams.filter { it.kind == StreamKind.Audio }.map { it.id }
				}
		}
}

/** The only retained draft; an entry recognizes its own by the saveable key, which is dropped on pop. */
private var draft: Draft? = null

internal fun EntryProviderScope<Route>.downloadEntries(nav: Navigator) {
	entry<DownloadRoute> { r ->
		DownloadScreen(r.source, { nav.push(DownloadDirRoute()) }, { nav.replaceTop(DownloadsRoute) }, nav::back) {
			nav.stacks.values.none { r in it }
		}
	}
	entry<DownloadsRoute> { DownloadsScreen() }
	entry<DownloadDirRoute> { r ->
		FolderPickerScreen(
			FolderPickerRoute(r.path, remote = true),
			{ target ->
				val next = DownloadDirRoute((target as? FolderPickerRoute)?.path)
				if (nav.currentStack?.lastOrNull() is DownloadDirRoute) nav.replaceTop(next) else nav.push(next)
			},
			nav::back
		) { path ->
			setDir(path)
			nav.pop()
		}
	}
}

/** The download folder must be writable. */
private fun setDir(dir: String) = scope.launch {
	notWritable =
		withContext(Dispatchers.IO) {
			val vfs = Vfs.of(dir)
			val probe = vfs.child(dir, ".fermata")
			runCatching {
				vfs.writeBytes(probe, ByteArray(0))
				vfs.delete(probe)
			}.isFailure
		}
	if (!notWritable) downloadDir = dir
}

private fun mb(bytes: Long) = "${bytes / 1_048_576} MB"

@Composable
private fun DownloadScreen(
	source: DownloadSource,
	onPickDir: () -> Unit,
	onStarted: () -> Unit,
	onBack: () -> Unit,
	left: () -> Boolean
) {
	val key = rememberSaveable { Random.nextLong() }
	val d = remember(key) { draft?.takeIf { it.key == key } ?: Draft(key, source) }
	// Disposed also while covered by the folder picker: keep the draft then.
	DisposableEffect(d) {
		if (draft !== d) {
			draft?.job?.cancel()
			draft = d
		}
		d.job.start()
		onDispose {
			if (left()) {
				d.job.cancel()
				if (draft === d) draft = null
			}
		}
	}
	Scaffold(topBar = { FermataTopBar(stringResource(Res.string.download)) }) { padding ->
		Column(Modifier.fillMaxSize().padding(padding)) {
			val info =
				d.info?.getOrElse { e ->
					Text(errorMessage(e), Modifier.padding(16.dp).weight(1f), MaterialTheme.colorScheme.error)
					ActionBar { SecondaryAction(stringResource(Res.string.nav_back), null, onBack) }
					return@Column
				}
			if (info == null) {
				Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
				return@Column
			}
			val byKind = info.streams.groupBy { it.kind }
			val canGenerate = info.streams.isEmpty() || StreamKind.Audio in byKind
			val texts = byKind[StreamKind.Subtitle].orEmpty().count { it.text && it.id in d.streams }
			val canTranslate = (d.generate && canGenerate) || texts > 0
			// Text subtitle files the task produces.
			val n = texts + (if (d.generate && canGenerate) 1 else 0) + (if (canTranslate) d.translate.size else 0)
			// The player shows at most 2 subtitles at once.
			val burn = d.burn && byKind[StreamKind.Video].orEmpty().any { it.id in d.streams }
			val full = burn && n >= 2
			val dir = downloadDir
			val minutes = d.minutes.toLongOrNull() ?: 0
			Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
				OutlinedTextField(
					d.name,
					{ d.name = it },
					Modifier.fillMaxWidth().padding(16.dp),
					label = { Text(stringResource(Res.string.addons_name)) },
					singleLine = true
				)
				Text(
					listOfNotNull(
						info.size.takeIf { it > 0 }?.let(::mb),
						info.durationMs.takeIf { it > 0 }?.let(::formatDuration),
						if (info.live) stringResource(Res.string.download_live) else null
					).joinToString(" · "),
					Modifier.padding(horizontal = 16.dp),
					style = MaterialTheme.typography.bodySmall
				)
				if (info.live) {
					OutlinedTextField(
						d.minutes,
						{ v -> d.minutes = v.filter { it in '0'..'9' }.take(5) },
						Modifier.fillMaxWidth().padding(16.dp),
						label = { Text(stringResource(Res.string.download_limit)) },
						keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
						singleLine = true
					)
				}
				Column(Modifier.fillMaxWidth().clickable(onClick = onPickDir).padding(16.dp)) {
					Text(stringResource(Res.string.download_dir), style = MaterialTheme.typography.bodyLarge)
					Text(
						if (dir.isEmpty()) {
							stringResource(Res.string.download_dir_none)
						} else {
							Vfs.of(dir).displayName(dir).takeIf { it != dir.substringAfterLast('/') } ?: dir
						},
						style = MaterialTheme.typography.bodySmall,
						color = if (dir.isEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
					)
				}
				if (notWritable) {
					Text(stringResource(Res.string.felex_dir_not_writable), Modifier.padding(16.dp), MaterialTheme.colorScheme.error)
				}
				byKind[StreamKind.Video]?.let { vs ->
					Header(stringResource(Res.string.module_video))
					vs.forEach { s ->
						Choice(label(s), s.id in d.streams, radio = true) {
							d.streams.removeAll { id -> vs.any { it.id == id } }
							d.streams += s.id
						}
					}
				}
				byKind[StreamKind.Audio]?.let { audio ->
					Header(stringResource(Res.string.download_audio))
					audio.forEach { s -> Choice(label(s), s.id in d.streams) { if (!d.streams.remove(s.id)) d.streams += s.id } }
				}
				val subs = byKind[StreamKind.Subtitle].orEmpty()
				if (canGenerate || subs.isNotEmpty()) Header(stringResource(Res.string.player_subtitles))
				subs.forEach { s ->
					Choice(label(s), s.id in d.streams, enabled = !full || !s.text || s.id in d.streams) {
						if (!d.streams.remove(s.id)) d.streams += s.id
					}
				}
				if (canGenerate) {
					Choice(stringResource(Res.string.download_generate), d.generate, enabled = !full || d.generate) {
						d.generate =
							!d.generate
					}
				}
				val langs = SubtitlesLangs.global.activeSubtitlePrefs()
				if (canGenerate && d.generate && langs.isNotEmpty()) {
					(listOf("auto") + langs).forEach { code ->
						val text = if (code == "auto") stringResource(Res.string.player_sub_auto) else languageDisplayName(code)
						Choice(text, code == d.lang, radio = true, indent = 32.dp) { d.lang = code }
					}
				}
				val translate = stringResource(Res.string.player_sub_translate)
				if (canGenerate || subs.any { it.text }) {
					translateLangs.ifEmpty { listOf(systemLanguage()) }.forEach { code ->
						Choice(
							"$translate: ${languageDisplayName(code)}",
							code in d.translate,
							enabled =
								canTranslate && (!full || code in d.translate)
						) {
							if (!d.translate.remove(code)) d.translate += code
						}
					}
				}
				if ((canGenerate || subs.isNotEmpty()) && byKind[StreamKind.Video].orEmpty().any { it.id in d.streams }) {
					Choice(stringResource(Res.string.download_burn), d.burn, enabled = d.burn || n in 1..2) { d.burn = !d.burn }
				}
			}
			ActionBar {
				PrimaryAction(
					stringResource(Res.string.download),
					Icons.Filled.Download,
					{
						if (dir.isEmpty()) return@PrimaryAction onPickDir()
						Downloader.start(
							DownloadSpec(
								source,
								info,
								dir,
								d.name.trim(),
								d.streams.toSet(),
								d.lang.takeIf { d.generate && canGenerate },
								if (canTranslate) d.translate.toList() else emptyList(),
								if (info.live) minutes * 60_000L else 0,
								burn && n in 1..2
							)
						)
						onStarted()
					},
					d.name.isNotBlank() &&
						(!info.live || minutes > 0) &&
						(info.streams.isEmpty() || info.streams.any { it.kind != StreamKind.Subtitle && it.id in d.streams })
				)
			}
		}
	}
}

private fun label(s: StreamDesc) = listOf(
	if (s.width > 0 && s.height > 0) "${s.width}x${s.height}" else "",
	if (s.bitrate > 0) "${s.bitrate / 1000} kbps" else "",
	s.codec,
	s.lang,
	s.name
).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { s.id }

@Composable
private fun Header(text: String) = Text(
	text,
	Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
	MaterialTheme.colorScheme.primary,
	style = MaterialTheme.typography.titleSmall
)

@Composable
private fun Choice(
	text: String,
	checked: Boolean,
	radio: Boolean = false,
	enabled: Boolean = true,
	indent: Dp = 0.dp,
	onClick: () -> Unit
) = Row(
	Modifier
		.fillMaxWidth()
		.selectable(checked, enabled = enabled, role = if (radio) Role.RadioButton else Role.Checkbox, onClick = onClick)
		.padding(start = 16.dp + indent, end = 16.dp, top = 4.dp, bottom = 4.dp),
	verticalAlignment = Alignment.CenterVertically
) {
	if (radio) RadioButton(checked, null, enabled = enabled) else Checkbox(checked, null, enabled = enabled)
	Text(
		text,
		Modifier.padding(start = 8.dp),
		if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
	)
}

@Composable
private fun DownloadsScreen() {
	val tasks by Downloader.tasks.collectAsState()
	Scaffold(topBar = { FermataTopBar(stringResource(Res.string.downloads)) }) { padding ->
		if (tasks.isEmpty()) {
			Box(Modifier.fillMaxSize().padding(padding), Alignment.Center) { Text(stringResource(Res.string.downloads_empty)) }
		} else {
			LazyColumn(Modifier.fillMaxSize().padding(padding)) {
				items(tasks, key = { it.id }) { t ->
					val s by t.state.collectAsState()
					val active = s.phase < DownloadPhase.Done
					Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
						Text(t.spec.name, style = MaterialTheme.typography.bodyLarge)
						Text(
							listOfNotNull(
								stringResource(
									when (s.phase) {
										DownloadPhase.Downloading -> Res.string.download_phase_downloading
										DownloadPhase.Recognizing -> Res.string.download_phase_recognizing
										DownloadPhase.Translating -> Res.string.download_phase_translating
										DownloadPhase.Burning -> Res.string.download_phase_burning
										DownloadPhase.Done -> Res.string.download_phase_done
										DownloadPhase.Failed -> Res.string.download_phase_failed
										DownloadPhase.Cancelled -> Res.string.download_phase_cancelled
									}
								),
								s.percent.takeIf { it >= 0 }?.let { "$it%" },
								s.bytes.takeIf { it > 0 }?.let(::mb)
							).joinToString(" · "),
							style = MaterialTheme.typography.bodySmall,
							color = MaterialTheme.colorScheme.onSurfaceVariant
						)
						if (active) {
							val m = Modifier.fillMaxWidth().padding(vertical = 4.dp)
							if (s.percent >= 0) LinearProgressIndicator({ s.percent / 100f }, m) else LinearProgressIndicator(m)
						}
						s.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
						Row(Modifier.fillMaxWidth(), Arrangement.End) {
							if (s.phase == DownloadPhase.Downloading && t.spec.info.live) {
								TextButton(t::stop) { Text(stringResource(Res.string.player_stop)) }
							}
							if (active) {
								TextButton(t::cancel) { Text(stringResource(Res.string.nav_cancel)) }
							} else {
								TextButton({ Downloader.remove(t) }) { Text(stringResource(Res.string.addons_remove)) }
							}
						}
					}
				}
			}
		}
	}
}
