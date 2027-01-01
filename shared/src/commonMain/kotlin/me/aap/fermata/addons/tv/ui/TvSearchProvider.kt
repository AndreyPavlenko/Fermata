package me.aap.fermata.addons.tv.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_pick_cancel
import fermata.shared.generated.resources.folders_pick_ok
import fermata.shared.generated.resources.search_all
import fermata.shared.generated.resources.search_channel
import fermata.shared.generated.resources.search_clear
import fermata.shared.generated.resources.search_from
import fermata.shared.generated.resources.search_group
import fermata.shared.generated.resources.search_now
import fermata.shared.generated.resources.search_source
import fermata.shared.generated.resources.search_to
import kotlin.time.Clock
import kotlinx.coroutines.flow.map
import me.aap.fermata.addon.SearchProvider
import me.aap.fermata.addons.tv.data.TvMediaProvider
import me.aap.fermata.addons.tv.data.TvProgramMedia
import me.aap.fermata.addons.tv.data.TvQuery
import me.aap.fermata.addons.tv.data.provider.TvSource
import me.aap.fermata.addons.tv.data.searchTv
import me.aap.fermata.core.util.formatDateTime
import me.aap.fermata.core.util.utcOffsetMs
import me.aap.fermata.ui.PopupKeys
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.DropdownMenu
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.SearchField
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** EPG search: the text matches the programs, the results are the found programs. */
internal object TvSearchProvider : SearchProvider {
	override val id = "tv"
	override val title = "TV"

	/** Null means all sources. */
	private var source by mutableStateOf<TvSource?>(null)
	private var group by mutableStateOf("")
	private var channel by mutableStateOf("")
	private var from by mutableStateOf<Long?>(null)
	private var to by mutableStateOf<Long?>(null)

	@Composable
	override fun Filters(onSearch: () -> Unit) {
		SourceField(source) { source = it }
		SearchField(group, Res.string.search_group, onSearch) { group = it }
		SearchField(channel, Res.string.search_channel, onSearch) { channel = it }
		TimeField(from, Res.string.search_from) { from = it }
		TimeField(to, Res.string.search_to) { to = it }
	}

	override fun search(text: String) = searchTv(
		source?.let(::listOf) ?: TvMediaProvider.sources.value,
		TvQuery(group.trim(), channel.trim(), text.trim(), from, to),
		Clock.System.now().toEpochMilliseconds()
	).map { h -> h.program?.let { TvProgramMedia(h.channel, it) } ?: h.channel }
}

/** Null [value] means all sources. */
@Composable
private fun SourceField(value: TvSource?, onChange: (TvSource?) -> Unit) = Box {
	var open by remember { mutableStateOf(false) }
	val all = stringResource(Res.string.search_all)
	OutlinedButton({ open = true }, Modifier.fillMaxWidth()) {
		Text(
			stringResource(
				Res.string.search_source,
				value?.name ?: all
			)
		)
	}
	DropdownMenu(open, { open = false }) {
		(listOf(null) + TvMediaProvider.sources.collectAsState().value).forEach { s ->
			DropdownMenuItem({ Text(s?.name ?: all) }, {
				onChange(s)
				open = false
			})
		}
	}
}

/** Null [value] means now. */
@Composable
private fun TimeField(value: Long?, label: StringResource, onChange: (Long?) -> Unit) {
	var picking by remember { mutableStateOf(false) }
	Row(verticalAlignment = Alignment.CenterVertically) {
		OutlinedButton({ picking = true }, Modifier.weight(1f)) {
			Text(stringResource(label, value?.let(::formatDateTime) ?: stringResource(Res.string.search_now)))
		}
		if (value != null) {
			IconButton({ onChange(null) }) { Icon(Icons.Filled.Clear, stringResource(Res.string.search_clear)) }
		}
	}
	if (picking) {
		DateTimePicker(value, {
			onChange(it)
			picking = false
		}) { picking = false }
	}
}

/** Date picker followed by time picker, in the local time zone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateTimePicker(value: Long?, onPick: (Long) -> Unit, onDismiss: () -> Unit) {
	val local = remember { (value ?: Clock.System.now().toEpochMilliseconds()).let { it + utcOffsetMs(it) } }
	val date = rememberDatePickerState(local)
	val time = rememberTimePickerState((local / HOUR % 24).toInt(), (local / MINUTE % 60).toInt())
	var pickTime by remember { mutableStateOf(false) }
	val ok = stringResource(Res.string.folders_pick_ok)
	val cancel: @Composable () -> Unit =
		{ TextButton(onDismiss) { Text(stringResource(Res.string.folders_pick_cancel)) } }
	val next: @Composable () -> Unit = {
		TextButton({ pickTime = true }, enabled = date.selectedDateMillis != null) { Text(ok) }
	}
	// The Material dialog fits the picker width, but cannot open in the car.
	if (!pickTime) {
		if (LocalCarKeyboard.current == null) {
			DatePickerDialog(onDismiss, next, dismissButton = cancel) {
				PopupKeys(onDismiss)
				DatePicker(date)
			}
		} else {
			AlertDialog(onDismiss, next, dismissButton = cancel, text = { DatePicker(date) })
		}
	} else {
		AlertDialog(onDismiss, {
			TextButton({
				val l = date.selectedDateMillis!!.let { it - it % DAY } + time.hour * HOUR + time.minute * MINUTE
				onPick(l - utcOffsetMs(l))
			}) { Text(ok) }
		}, dismissButton = cancel, text = { TimePicker(time) })
	}
}

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR
