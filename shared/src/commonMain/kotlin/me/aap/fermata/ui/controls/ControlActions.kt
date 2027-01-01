package me.aap.fermata.ui.controls

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.player_audio_track
import fermata.shared.generated.resources.player_speed
import fermata.shared.generated.resources.player_sub_auto
import fermata.shared.generated.resources.player_sub_generate
import fermata.shared.generated.resources.player_sub_generated
import fermata.shared.generated.resources.player_sub_off
import fermata.shared.generated.resources.player_sub_select_source_lang
import fermata.shared.generated.resources.player_sub_select_target_lang
import fermata.shared.generated.resources.player_sub_select_translate_stream
import fermata.shared.generated.resources.player_sub_translate
import fermata.shared.generated.resources.player_subtitles
import kotlinx.coroutines.launch
import me.aap.fermata.addon.ControlAction
import me.aap.fermata.addon.PlayerControls
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.playback.PlaybackService
import me.aap.fermata.player.SubTrack
import me.aap.fermata.player.TrackId
import me.aap.fermata.player.subtitles.SubtitlesLangs
import me.aap.fermata.player.subtitles.TranslateLang
import me.aap.fermata.player.subtitles.activeSubtitlePrefs
import me.aap.fermata.player.subtitles.defaultTranslateLang
import me.aap.fermata.player.subtitles.languageDisplayName
import me.aap.fermata.player.subtitles.translateLangs
import me.aap.fermata.player.subtitles.translationSourceLanguages
import me.aap.fermata.player.text
import me.aap.fermata.ui.component.BlockNativeSurfaces
import me.aap.fermata.ui.component.DropdownMenu
import org.jetbrains.compose.resources.stringResource

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

/** Speed, audio track (only if there are several), subtitles and cast; [ActionRow] adds stop after them when there is room. */
internal val builtInActions =
	listOf(
		ControlAction("speed", 10) {
			val speed by select { it.speed }
			MenuPill(
				"$speed×",
				stringResource(Res.string.player_speed, speed.toString()),
				SPEEDS,
				speed,
				{ "$it×" },
				active = speed != 1f,
				onPick = setSpeed
			)
		},
		ControlAction("audio_track", 20) {
			val tracks by select { it.audioTracks }
			val index by select { it.audioTrack }
			if (tracks.size > 1) {
				val current = tracks.find { it.index == index }
				MenuPill(
					current?.label ?: stringResource(Res.string.player_audio_track),
					stringResource(Res.string.player_audio_track),
					tracks,
					current,
					{ it.label }
				) { setAudioTrack(it.index) }
			}
		},
		ControlAction("subtitles", 25) { SubtitleButton(this) },
		ControlAction("cast", 30) { CastButton(false) }
	)

/**
 * Tonal CC button (checked while subtitles are shown or the menu is open) with a [DropdownMenu]: off, generate,
 * translate and the text tracks (a second pick adds it as secondary). Generate and Translate replace the items by
 * their [SubMenu]s.
 */
@Composable
internal fun SubtitleButton(controls: PlayerControls, modifier: Modifier = Modifier) = Box {
	var open by remember { mutableStateOf(false) }
	var sub by remember { mutableStateOf<SubMenu?>(null) }
	val close = {
		open = false
		sub = null
	}
	val on by controls.select { it.subTrack != null }
	ActionIconButton(on || open, { open = true }, modifier) {
		Icon(Icons.Filled.ClosedCaption, stringResource(Res.string.player_subtitles))
	}
	if (open) BlockNativeSurfaces()
	DropdownMenu(open, close) {
		val service = controls.service
		val choices = subtitleChoices(service) { m -> sub = m }
		val m = sub
		if (m != null) {
			Text(
				m.title,
				Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
				color = MaterialTheme.colorScheme.onSurfaceVariant,
				style = MaterialTheme.typography.labelMedium
			)
			HorizontalDivider()
			m.labels.forEachIndexed { i, l -> MenuItem(l, i == m.checked) { m.pick(i) } }
		} else {
			val sel by controls.select { it.subTrack to it.subTrack2 }
			val tracks by controls.select { it.subTracks }
			val whisper by service.whisperProgress.collectAsStateWithLifecycle()
			val translate by service.translateProgress.collectAsStateWithLifecycle()
			val shown = { track: TrackId -> sel.first == track || sel.second == track }
			val translated = sel.first?.isTranslated == true || sel.second?.isTranslated == true
			val progress = { label: String, percent: Int? -> percent?.let { "$label ($it%)" } ?: label }
			MenuItem(stringResource(Res.string.player_sub_off), sel.first == null) {
				service.setSubTracks(null)
				close()
			}
			MenuItem(progress(stringResource(Res.string.player_sub_generate), whisper), shown(TrackId.Generated)) {
				if (shown(TrackId.Generated)) service.toggleSubTrack(TrackId.Generated) else choices.generate()
			}
			MenuItem(progress(stringResource(Res.string.player_sub_translate), translate), translated) {
				if (translated) service.hideTranslation() else choices.translate()
			}
			// Items keep the menu open so a second track can be paired.
			tracks.forEachIndexed { i, t ->
				if (t.isText) MenuItem(t.label(i), shown(t.id)) { service.toggleSubTrack(t.id) }
			}
		}
	}
}

/** The language and title, else the number of the [i]th track. */
internal fun SubTrack.label(i: Int) = text.ifEmpty { "#${i + 1}" }

/** Options replacing the items of a subtitle menu: [title], [labels], the [checked] one (-1 = none), [pick] by index. */
internal class SubMenu(val title: String, val labels: List<String>, val checked: Int, val pick: (Int) -> Unit)

/** Generate and Translate of a subtitle menu, showing their [SubMenu]s by `show`, null when done. */
internal class SubtitleChoices(val generate: () -> Unit, val translate: () -> Unit)

/**
 * Generate picks the recognition language if there are several; Translate picks the stream, the target language if
 * there are several, then the source language if the stream does not specify it.
 */
@Composable
internal fun subtitleChoices(service: PlaybackService, show: (SubMenu?) -> Unit): SubtitleChoices {
	val auto = stringResource(Res.string.player_sub_auto)
	val generated = stringResource(Res.string.player_sub_generated)
	val selectSourceLang = stringResource(Res.string.player_sub_select_source_lang)
	val selectTargetLang = stringResource(Res.string.player_sub_select_target_lang)
	val selectTranslateStream = stringResource(Res.string.player_sub_select_translate_stream)
	val scope = rememberCoroutineScope()
	val name = { code: String -> if (code.isEmpty()) auto else languageDisplayName(code) }
	val choose = { title: String, codes: List<String>, pick: (String) -> Unit ->
		if (codes.size >
			1
		) {
			show(SubMenu(title, codes.map(name), -1) { pick(codes[it]) })
		} else {
			pick(codes.firstOrNull().orEmpty())
		}
	}
	return SubtitleChoices({
		val codes = MediaPrefs[service.current.value, SubtitlesLangs].activeSubtitlePrefs()
		choose(selectSourceLang, if (codes.size > 1) listOf("") + codes else codes) {
			service.generateSubtitles(it)
			show(null)
		}
	}) {
		val texts =
			service.state.value.subTracks
				.withIndex()
				.filter { it.value.isText }
		val pickSrc = { src: TrackId ->
			choose(selectTargetLang, translateLangs) { tgt ->
				if (src.isGenerated || service.sourceLang(src).isNotEmpty()) {
					service.translateSubtitles(tgt, src)
					show(null)
				} else {
					scope.launch {
						val target = tgt.ifEmpty { MediaPrefs[service.current.value, TranslateLang].ifEmpty { defaultTranslateLang() } }
						val langs = translationSourceLanguages(target)
						show(
							SubMenu(selectSourceLang, langs.map(name), -1) {
								service.translateSubtitles(tgt, src, langs[it])
								show(null)
							}
						)
					}
				}
			}
		}
		if (texts.isEmpty()) {
			pickSrc(TrackId.Generated)
		} else {
			val srcs = listOf(TrackId.Generated) + texts.map { it.value.id }
			show(
				SubMenu(
					selectTranslateStream,
					listOf(generated) + texts.map { (i, t) ->
						t.label(i)
					},
					-1
				) { pickSrc(srcs[it]) }
			)
		}
	}
}

/** An [ActionPill] opening a [DropdownMenu] of [items], [selected] checked. */
@Composable
private fun <T> MenuPill(
	label: String,
	description: String,
	items: List<T>,
	selected: T?,
	itemLabel: (T) -> String,
	active: Boolean = false,
	onPick: (T) -> Unit
) = Box {
	var open by remember { mutableStateOf(false) }
	ActionPill(label, open || active, { open = true }, description = description)
	if (open) BlockNativeSurfaces()
	DropdownMenu(open, { open = false }) {
		items.forEach { item ->
			MenuItem(itemLabel(item), item == selected) {
				onPick(item)
				open = false
			}
		}
	}
}

@Composable
private fun MenuItem(label: String, checked: Boolean, onClick: () -> Unit) = DropdownMenuItem({
	Text(label)
}, onClick, trailingIcon = if (checked) ({ Icon(Icons.Filled.Check, null) }) else null)
