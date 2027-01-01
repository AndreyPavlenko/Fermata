package me.aap.fermata.addons.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.folders_pick_cancel
import fermata.shared.generated.resources.module_tv
import fermata.shared.generated.resources.player_collapsed
import fermata.shared.generated.resources.player_expanded
import fermata.shared.generated.resources.player_retry
import fermata.shared.generated.resources.search_empty
import fermata.shared.generated.resources.server_password_hide
import fermata.shared.generated.resources.server_password_show
import fermata.shared.generated.resources.sort
import fermata.shared.generated.resources.sort_name
import fermata.shared.generated.resources.sort_original
import fermata.shared.generated.resources.tv_add_m3u
import fermata.shared.generated.resources.tv_add_source
import fermata.shared.generated.resources.tv_add_xtream
import fermata.shared.generated.resources.tv_advanced
import fermata.shared.generated.resources.tv_archive
import fermata.shared.generated.resources.tv_archive_correction
import fermata.shared.generated.resources.tv_archive_correction_range
import fermata.shared.generated.resources.tv_archive_days
import fermata.shared.generated.resources.tv_archive_days_range
import fermata.shared.generated.resources.tv_archive_days_xtream
import fermata.shared.generated.resources.tv_archive_days_xtream_range
import fermata.shared.generated.resources.tv_archive_finished
import fermata.shared.generated.resources.tv_archive_hint
import fermata.shared.generated.resources.tv_archive_mode
import fermata.shared.generated.resources.tv_archive_mode_append
import fermata.shared.generated.resources.tv_archive_mode_default
import fermata.shared.generated.resources.tv_archive_mode_disabled
import fermata.shared.generated.resources.tv_archive_mode_flussonic
import fermata.shared.generated.resources.tv_archive_mode_flussonic_ts
import fermata.shared.generated.resources.tv_archive_mode_shift
import fermata.shared.generated.resources.tv_archive_mode_xtream
import fermata.shared.generated.resources.tv_archive_override
import fermata.shared.generated.resources.tv_archive_query
import fermata.shared.generated.resources.tv_browse
import fermata.shared.generated.resources.tv_edit
import fermata.shared.generated.resources.tv_edit_m3u
import fermata.shared.generated.resources.tv_edit_xtream
import fermata.shared.generated.resources.tv_empty
import fermata.shared.generated.resources.tv_epg
import fermata.shared.generated.resources.tv_epg_hint
import fermata.shared.generated.resources.tv_name
import fermata.shared.generated.resources.tv_name_taken
import fermata.shared.generated.resources.tv_pass
import fermata.shared.generated.resources.tv_refresh
import fermata.shared.generated.resources.tv_remove
import fermata.shared.generated.resources.tv_required
import fermata.shared.generated.resources.tv_save
import fermata.shared.generated.resources.tv_search
import fermata.shared.generated.resources.tv_select_type
import fermata.shared.generated.resources.tv_server
import fermata.shared.generated.resources.tv_timeshift
import fermata.shared.generated.resources.tv_timeshift_hint
import fermata.shared.generated.resources.tv_timeshift_range
import fermata.shared.generated.resources.tv_type_iptv_org
import fermata.shared.generated.resources.tv_type_iptv_org_hint
import fermata.shared.generated.resources.tv_type_m3u
import fermata.shared.generated.resources.tv_type_m3u_hint
import fermata.shared.generated.resources.tv_type_xtream
import fermata.shared.generated.resources.tv_type_xtream_hint
import fermata.shared.generated.resources.tv_url
import fermata.shared.generated.resources.tv_user
import kotlin.time.Clock
import kotlinx.coroutines.launch
import me.aap.fermata.addons.tv.TvRoute
import me.aap.fermata.addons.tv.data.TvMediaProvider
import me.aap.fermata.addons.tv.data.provider.CatchupConfig
import me.aap.fermata.addons.tv.data.provider.CatchupMode
import me.aap.fermata.addons.tv.data.provider.IptvOrg
import me.aap.fermata.addons.tv.data.provider.TvChannel
import me.aap.fermata.addons.tv.data.provider.TvGroup
import me.aap.fermata.addons.tv.data.provider.TvSort
import me.aap.fermata.addons.tv.data.provider.TvSortBy
import me.aap.fermata.addons.tv.data.provider.TvSortReverse
import me.aap.fermata.addons.tv.data.provider.TvSource
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.Log
import me.aap.fermata.download.DownloadSource
import me.aap.fermata.download.ui.DownloadRoute
import me.aap.fermata.media.Browsable
import me.aap.fermata.media.Media
import me.aap.fermata.media.MediaPrefs
import me.aap.fermata.nav.MediaRoute
import me.aap.fermata.nav.MediaSettingsRoute
import me.aap.fermata.nav.MenuAction
import me.aap.fermata.nav.Route
import me.aap.fermata.nav.route
import me.aap.fermata.ui.PopupKeys
import me.aap.fermata.ui.component.ActionBar
import me.aap.fermata.ui.component.AddToPlaylistBar
import me.aap.fermata.ui.component.BlockNativeSurfaces
import me.aap.fermata.ui.component.ConfirmRemoveDialog
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.LocalCarKeyboard
import me.aap.fermata.ui.component.MediaList
import me.aap.fermata.ui.component.MediaSelection
import me.aap.fermata.ui.component.PreferenceRow
import me.aap.fermata.ui.component.PrimaryAction
import me.aap.fermata.ui.component.SecondaryAction
import me.aap.fermata.ui.component.SortMenu
import me.aap.fermata.ui.component.errorMessage
import me.aap.fermata.ui.component.mediaCount
import me.aap.fermata.ui.component.rememberChildren
import me.aap.fermata.ui.component.rememberFilterState
import me.aap.fermata.ui.component.rememberMedia
import me.aap.fermata.ui.component.rememberMeta
import me.aap.fermata.ui.component.rememberTextFieldState
import me.aap.fermata.ui.component.rememberTrail
import me.aap.fermata.ui.controls.subtitlesShown
import me.aap.fermata.ui.excludeKeyBindingsOnFocus
import me.aap.fermata.ui.focusRing
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TvScreen(route: Route, onNavigate: (Route) -> Unit, onOpen: (Media) -> Unit, onBack: () -> Unit = {}) {
	var pendingRemoval by remember { mutableStateOf<TvSource?>(null) }
	val media = (route as? MediaRoute)?.let { rememberMedia(it.id) }
	val meta = rememberMeta(media)
	val filter = rememberFilterState()
	// New sources are the last ones: out of view in a long list, or hidden by the filter.
	val added = remember { TvMediaProvider.added.takeIf { route is MediaRoute } }
	LaunchedEffect(added) {
		if (added == null) return@LaunchedEffect
		TvMediaProvider.added = null
		filter.close()
	}
	val scope = rememberCoroutineScope()
	val selection =
		remember {
			MediaSelection({ onNavigate(MediaSettingsRoute(it.id)) }) { m ->
				if (m is TvChannel) {
					scope.launch {
						runCatching { m.url() }
							.onSuccess { url ->
								val end =
									if (m.live) {
										runCatching {
											m
												.program(
													Clock.System.now().toEpochMilliseconds()
												)?.end
										}.getOrNull() ?: 0
									} else {
										0
									}
								onNavigate(DownloadRoute(DownloadSource(url, m.name, endMs = end)))
							}.onFailure { Log.e(it) { "Failed to resolve the URL of ${m.name}" } }
					}
				}
			}
		}
	val openEpg = { ch: TvChannel -> onNavigate(TvRoute.Epg(ch.id)) }
	val title =
		when (route) {
			is TvRoute.SelectType -> {
				stringResource(Res.string.tv_select_type)
			}

			is TvRoute.M3uForm -> {
				stringResource(if (route.sourceId == null) Res.string.tv_add_m3u else Res.string.tv_edit_m3u)
			}

			is TvRoute.XtreamForm -> {
				stringResource(if (route.sourceId == null) Res.string.tv_add_xtream else Res.string.tv_edit_xtream)
			}

			is TvRoute.IptvOrgForm -> {
				stringResource(Res.string.tv_type_iptv_org)
			}

			else -> {
				if (media === TvMediaProvider) {
					stringResource(Res.string.module_tv)
				} else {
					meta?.title
						?: media?.name.orEmpty()
				}
			}
		}
	val source =
		when (media) {
			is TvSource -> media
			is TvGroup -> media.source
			else -> null
		}
	val sortable = (media as? Browsable)?.takeIf { source != null }
	var sortOpen by remember(media?.id) { mutableStateOf(false) }
	val subtitles = subtitlesShown(media?.id)
	val bar = TopAppBarDefaults.pinnedScrollBehavior()
	val children = rememberChildren(media as? Browsable)
	BoxWithConstraints(Modifier.fillMaxSize().nestedScroll(bar.nestedScrollConnection)) {
		val compact = maxWidth < 600.dp
		val showSort = maxWidth >= SORT_ACTION_MIN_WIDTH
		Column(Modifier.fillMaxSize()) {
			if (!subtitles) {
				val sortLabel = stringResource(Res.string.sort)
				FermataTopBar(
					title,
					trail = rememberTrail(media, stringResource(Res.string.module_tv), onOpen),
					count = mediaCount(children?.getOrNull()),
					filter = filter.takeIf { route is MediaRoute },
					overflow =
						if (sortable != null && !showSort) {
							listOf(MenuAction("tv-sort", sortLabel, Icons.AutoMirrored.Filled.Sort) { sortOpen = true })
						} else {
							emptyList()
						},
					scrollBehavior = bar
				) {
					source?.let { src ->
						IconButton({ TvMediaProvider.reload(src) }) { Icon(Icons.Filled.Refresh, stringResource(Res.string.tv_refresh)) }
					}
					if (sortable != null) {
						Box {
							if (showSort) {
								val active = MediaPrefs[sortable, TvSortBy] != TvSort.Original || MediaPrefs[sortable, TvSortReverse]
								IconButton({ sortOpen = true }) {
									Icon(
										Icons.AutoMirrored.Filled.Sort,
										sortLabel,
										tint = if (active) MaterialTheme.colorScheme.primary else LocalContentColor.current
									)
								}
							}
							SortMenu(
								sortable,
								TvSortBy,
								TvSortReverse,
								TvSort.entries,
								{ if (it == TvSort.Name) Res.string.sort_name else Res.string.sort_original },
								sortOpen
							) { sortOpen = false }
						}
					}
				}
			}
			Box(Modifier.fillMaxWidth().weight(1f)) {
				when (route) {
					is TvRoute.SelectType -> {
						Column(Modifier.align(Alignment.TopCenter).widthIn(max = FORM_MAX_WIDTH).fillMaxWidth()) {
							val type = @Composable { icon: ImageVector, name: StringResource, hint: StringResource, to: Route ->
								PreferenceRow(
									icon,
									stringResource(name),
									summary = stringResource(hint),
									onClick = { onNavigate(to) },
									trailing = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) }
								)
							}
							type(
								Icons.AutoMirrored.Filled.PlaylistPlay,
								Res.string.tv_type_m3u,
								Res.string.tv_type_m3u_hint,
								TvRoute.M3uForm()
							)
							type(Icons.Filled.Dns, Res.string.tv_type_xtream, Res.string.tv_type_xtream_hint, TvRoute.XtreamForm())
							type(Icons.Filled.Public, Res.string.tv_type_iptv_org, Res.string.tv_type_iptv_org_hint, TvRoute.IptvOrgForm)
						}
					}

					is TvRoute.M3uForm -> {
						M3uForm(TvMediaProvider.source(route.sourceId) as? TvSource.M3u, onBack) { onNavigate(TvMediaProvider.route()) }
					}

					is TvRoute.XtreamForm -> {
						XtreamForm(TvMediaProvider.source(route.sourceId) as? TvSource.Xtream, onBack) {
							onNavigate(TvMediaProvider.route())
						}
					}

					is TvRoute.IptvOrgForm -> {
						IptvOrgForm(onBack) { onNavigate(TvMediaProvider.route()) }
					}

					else -> {
						MediaList(
							media as? Browsable,
							onOpen,
							children = children,
							empty = {
								Text(stringResource(Res.string.tv_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
							},
							onMove =
								if (media === TvMediaProvider) {
									(
										{ from, to ->
											TvMediaProvider.move(from as TvSource, to as TvSource)
										}
										)
								} else {
									null
								},
							filter = filter.text,
							onRight = { (it as? TvChannel)?.takeIf { ch -> ch.live }?.also(openEpg) != null },
							selection = selection,
							reveal = added
						) { m ->
							if (m is TvSource) {
								Row {
									IconButton({
										onNavigate(
											when (m) {
												is TvSource.M3u -> TvRoute.M3uForm(m.uid)
												is TvSource.Xtream -> TvRoute.XtreamForm(m.uid)
											}
										)
									}) { Icon(Icons.Filled.Edit, stringResource(Res.string.tv_edit)) }
									IconButton({ pendingRemoval = m }) { Icon(Icons.Filled.Delete, stringResource(Res.string.tv_remove)) }
								}
							} else if (m is TvChannel && m.live) {
								EpgAction(compact) { openEpg(m) }
							}
						}
					}
				}
			}
			if (selection.active) {
				AddToPlaylistBar(selection)
			} else if (media === TvMediaProvider) {
				ActionBar {
					PrimaryAction(stringResource(Res.string.tv_add_source), Icons.Filled.Add, { onNavigate(TvRoute.SelectType) })
				}
			}
		}
	}
	pendingRemoval?.let { src ->
		ConfirmRemoveDialog(src.name, onConfirm = {
			pendingRemoval = null
			TvMediaProvider.remove(src)
		}, onDismiss = { pendingRemoval = null })
	}
}

private val SORT_ACTION_MIN_WIDTH = 480.dp
private val FORM_MAX_WIDTH = 720.dp

/** [advanced] is collapsible, but forced open while invalid so a disabled Save is never unexplained. */
@Composable
private fun Form(
	requiredValid: Boolean,
	advancedValid: Boolean,
	onSave: () -> Unit,
	onCancel: () -> Unit,
	advanced: @Composable () -> Unit,
	content: @Composable () -> Unit
) = Column(Modifier.fillMaxSize().imePadding()) {
	Box(
		Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
		contentAlignment = Alignment.TopCenter
	) {
		Column(
			Modifier
				.widthIn(max = FORM_MAX_WIDTH)
				.fillMaxWidth()
				.padding(16.dp),
			verticalArrangement = Arrangement.spacedBy(12.dp)
		) {
			content()
			var expanded by rememberSaveable { mutableStateOf(false) }
			val open = expanded || !advancedValid
			val state = stringResource(if (open) Res.string.player_expanded else Res.string.player_collapsed)
			PreferenceRow(
				Icons.Filled.Tune,
				stringResource(Res.string.tv_advanced),
				Modifier.semantics { stateDescription = state },
				onClick = { expanded = !open },
				trailing = { Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null) }
			)
			if (open) advanced()
		}
	}
	ActionBar {
		SecondaryAction(stringResource(Res.string.folders_pick_cancel), Icons.Filled.Close, onCancel)
		PrimaryAction(stringResource(Res.string.tv_save), Icons.Filled.Check, onSave, requiredValid && advancedValid)
	}
}

@Composable
private fun Field(
	value: String,
	label: String,
	password: Boolean = false,
	singleLine: Boolean = true,
	required: Boolean = false,
	isError: Boolean = false,
	keyboardType: KeyboardType = if (password) KeyboardType.Password else KeyboardType.Text,
	imeAction: ImeAction = if (singleLine) ImeAction.Next else ImeAction.Default,
	onAction: (() -> Unit)? = null,
	hint: String? = null,
	trailing: @Composable (() -> Unit)? = null,
	onChange: (String) -> Unit
) {
	var touched by rememberSaveable(label) { mutableStateOf(false) }
	val missing = required && touched && value.isBlank()
	val err = isError || missing
	val handleChange: (String) -> Unit = {
		touched = true
		onChange(it)
	}
	val focusManager = LocalFocusManager.current
	val performAction: () -> Unit = onAction ?: {
		if (imeAction == ImeAction.Next) focusManager.moveFocus(FocusDirection.Next) else focusManager.clearFocus()
	}
	val m = Modifier.fillMaxWidth().excludeKeyBindingsOnFocus()
	val l = @Composable { Text(if (required) "$label *" else label) }
	val supporting =
		(
			if (missing) {
				stringResource(Res.string.tv_required)
			} else {
				hint ?: if (required && value.isBlank()) stringResource(Res.string.tv_required) else null
			}
			)?.let { @Composable { Text(it) } }
	val ko = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction)
	if (password) {
		var showPassword by remember { mutableStateOf(false) }
		OutlinedSecureTextField(
			rememberTextFieldState(value, handleChange),
			m,
			label = { l() },
			supportingText = supporting,
			isError = err,
			keyboardOptions = ko,
			onKeyboardAction = { performAction() },
			textObfuscationMode = if (showPassword) TextObfuscationMode.Visible else TextObfuscationMode.System,
			trailingIcon = trailing ?: {
				IconButton({ showPassword = !showPassword }) {
					Icon(
						if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
						stringResource(if (showPassword) Res.string.server_password_hide else Res.string.server_password_show)
					)
				}
			}
		)
	} else {
		OutlinedTextField(
			value,
			handleChange,
			m,
			label = l,
			supportingText = supporting,
			isError = err,
			keyboardOptions = ko,
			keyboardActions =
				KeyboardActions(
					onNext = { performAction() },
					onDone = { performAction() },
					onSearch = { performAction() }
				),
			singleLine = singleLine,
			minLines = if (singleLine) 1 else 3,
			trailingIcon = trailing
		)
	}
}

private fun String.defaultName() = trimEnd('/').substringAfterLast('/').substringBefore('?')

private fun nameTaken(name: String, uid: String?) =
	TvMediaProvider.sources.value.any { it.name == name && it.uid != uid }

@Composable
private fun NameField(value: String, taken: Boolean, onChange: (String) -> Unit) = Field(
	value,
	stringResource(Res.string.tv_name),
	isError = taken,
	hint = if (taken) stringResource(Res.string.tv_name_taken) else null,
	onChange = onChange
)

@Composable
private fun M3uForm(source: TvSource.M3u?, onCancel: () -> Unit, onDone: () -> Unit) {
	var name by rememberSaveable(source?.uid) { mutableStateOf(source?.name ?: "") }
	var url by rememberSaveable(source?.uid) { mutableStateOf(source?.url ?: "") }
	var epg by rememberSaveable(source?.uid) { mutableStateOf(source?.epg?.joinToString("\n") ?: "") }
	var timeshift by rememberSaveable(source?.uid) { mutableStateOf(source?.timeshift?.toString() ?: "0") }
	val archive =
		rememberSaveable(source?.uid, saver = ArchiveState.Saver) {
			ArchiveState(source?.catchup ?: CatchupConfig(), true)
		}
	val pick =
		if (LocalCarKeyboard.current == null && !getPlatform().isTv) {
			getPlatform().filePicker { p -> p?.let { url = it.toString() } }
		} else {
			null
		}
	val catchup = archive.config()
	val u = url.trim()
	val sourceName = name.trim().ifEmpty { u.defaultName() }
	val taken = nameTaken(sourceName, source?.uid)
	val requiredValid = u.isNotEmpty() && !taken
	val advancedValid = timeshift.validTimeshift() && catchup != null
	val submit: () -> Unit = submit@{
		// A repeated tap while the form is closing.
		if (nameTaken(sourceName, source?.uid)) return@submit
		val updated =
			TvSource.M3u(
				source?.uid ?: TvMediaProvider.newId(),
				sourceName,
				u,
				epg.lines().map(String::trim).filter(String::isNotEmpty),
				timeshift.toInt(),
				catchup!!
			)
		if (source == null) TvMediaProvider.add(updated) else TvMediaProvider.update(updated)
		onDone()
	}
	val focusManager = LocalFocusManager.current
	Form(requiredValid, advancedValid, submit, onCancel, {
		Field(
			epg,
			stringResource(Res.string.tv_epg),
			singleLine = false,
			keyboardType = KeyboardType.Uri,
			hint = stringResource(Res.string.tv_epg_hint)
		) { epg = it }
		TimeshiftField(timeshift, imeAction = if (archive.enabled) ImeAction.Next else ImeAction.Done) { timeshift = it }
		ArchiveFields(archive)
	}) {
		NameField(name, taken) { name = it }
		Field(
			url,
			stringResource(Res.string.tv_url),
			required = true,
			keyboardType = KeyboardType.Uri,
			imeAction = ImeAction.Done,
			onAction = { if (requiredValid && advancedValid) submit() else focusManager.clearFocus() },
			trailing = pick?.let { p ->
				{ IconButton(p) { Icon(Icons.Filled.FolderOpen, stringResource(Res.string.tv_browse)) } }
			}
		) { url = it }
	}
}

private fun String.validTimeshift() = toIntOrNull()?.let { it in -24..24 } == true

@Composable
private fun TimeshiftField(value: String, imeAction: ImeAction = ImeAction.Next, onChange: (String) -> Unit) {
	val range = stringResource(Res.string.tv_timeshift_range)
	Field(
		value,
		stringResource(Res.string.tv_timeshift),
		isError = !value.validTimeshift(),
		keyboardType = KeyboardType.Number,
		imeAction = imeAction,
		hint = if (value.validTimeshift()) "${stringResource(Res.string.tv_timeshift_hint)} ($range)" else range,
		onChange = onChange
	)
}

@Composable
private fun XtreamForm(source: TvSource.Xtream?, onCancel: () -> Unit, onDone: () -> Unit) {
	var name by rememberSaveable(source?.uid) { mutableStateOf(source?.name ?: "") }
	var server by rememberSaveable(source?.uid) { mutableStateOf(source?.server ?: "") }
	var user by rememberSaveable(source?.uid) { mutableStateOf(source?.user ?: "") }
	var pass by rememberSaveable(source?.uid) { mutableStateOf(source?.pass ?: "") }
	var timeshift by rememberSaveable(source?.uid) { mutableStateOf(source?.timeshift?.toString() ?: "0") }
	val archive =
		rememberSaveable(source?.uid, saver = ArchiveState.Saver) {
			ArchiveState(source?.catchup ?: CatchupConfig(days = 0), false)
		}
	val catchup = archive.config()
	val s = server.trim()
	val sourceName = name.trim().ifEmpty { s.defaultName() }
	val taken = nameTaken(sourceName, source?.uid)
	val requiredValid = s.isNotEmpty() && user.isNotBlank() && !taken
	val advancedValid = timeshift.validTimeshift() && catchup != null
	val submit: () -> Unit = submit@{
		// A repeated tap while the form is closing.
		if (nameTaken(sourceName, source?.uid)) return@submit
		val updated =
			TvSource.Xtream(
				source?.uid ?: TvMediaProvider.newId(),
				sourceName,
				s,
				user.trim(),
				pass,
				timeshift.toInt(),
				catchup!!
			)
		if (source == null) TvMediaProvider.add(updated) else TvMediaProvider.update(updated)
		onDone()
	}
	val focusManager = LocalFocusManager.current
	Form(
		requiredValid,
		advancedValid,
		submit,
		onCancel,
		{
			TimeshiftField(timeshift, imeAction = if (archive.enabled) ImeAction.Next else ImeAction.Done) { timeshift = it }
			ArchiveFields(archive)
		}
	) {
		NameField(name, taken) { name = it }
		Field(server, stringResource(Res.string.tv_server), required = true, keyboardType = KeyboardType.Uri) { server = it }
		Field(user, stringResource(Res.string.tv_user), required = true) { user = it }
		Field(
			pass,
			stringResource(Res.string.tv_pass),
			password = true,
			imeAction = ImeAction.Done,
			onAction = { if (requiredValid && advancedValid) submit() else focusManager.clearFocus() }
		) { pass = it }
	}
}

/** Archive form state; [m3u] enables the M3U-only fields. */
private class ArchiveState(c: CatchupConfig, val m3u: Boolean) {
	var enabled by mutableStateOf(c.enabled)
	var mode by mutableStateOf(c.mode)
	var override by mutableStateOf(c.override)
	var query by mutableStateOf(c.query)
	var days by mutableStateOf(c.days.toString())
	var correction by mutableStateOf(c.correction.toString())
	var finished by mutableStateOf(c.finishedOnly)

	fun parsedDays() = days.trim().toIntOrNull()?.takeIf { it in (if (m3u) 1 else 0)..30 }

	fun parsedCorrection() = correction.trim().toFloatOrNull()?.takeIf { it in -12f..14f && (it * 2) % 1f == 0f }

	/** Null if invalid. */
	fun config(): CatchupConfig? {
		val d = parsedDays() ?: return null
		val corr = parsedCorrection() ?: return null
		return CatchupConfig(enabled, mode, override, query.trim(), d, corr, finished)
	}

	companion object {
		val Saver =
			listSaver<ArchiveState, Any>(
				save = { listOf(it.m3u, it.enabled, it.mode.ordinal, it.override, it.query, it.days, it.correction, it.finished) },
				restore = {
					ArchiveState(CatchupConfig(), it[0] as Boolean).apply {
						enabled = it[1] as Boolean
						mode = CatchupMode.entries[it[2] as Int]
						override = it[3] as Boolean
						query = it[4] as String
						days = it[5] as String
						correction = it[6] as String
						finished = it[7] as Boolean
					}
				}
			)
	}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArchiveFields(s: ArchiveState) {
	Toggle(stringResource(Res.string.tv_archive), s.enabled, switch = true, stringResource(Res.string.tv_archive_hint)) {
		s.enabled =
			it
	}
	if (!s.enabled) return
	if (s.m3u) {
		var expanded by remember { mutableStateOf(false) }
		ExposedDropdownMenuBox(expanded, { expanded = it }) {
			OutlinedTextField(
				stringResource(s.mode.label()),
				{},
				Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
				readOnly = true,
				label = { Text(stringResource(Res.string.tv_archive_mode)) },
				trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) }
			)
			if (expanded) BlockNativeSurfaces()
			ExposedDropdownMenu(expanded, { expanded = false }) {
				if (expanded) PopupKeys { expanded = false }
				CatchupMode.entries.filter { it != CatchupMode.Xtream }.forEach { m ->
					DropdownMenuItem({ Text(stringResource(m.label())) }, {
						s.mode = m
						expanded = false
					})
				}
			}
		}
		Toggle(stringResource(Res.string.tv_archive_override), s.override) { s.override = it }
		Field(s.query, stringResource(Res.string.tv_archive_query)) { s.query = it }
	}
	Field(
		s.days,
		stringResource(if (s.m3u) Res.string.tv_archive_days else Res.string.tv_archive_days_xtream),
		isError = s.parsedDays() == null,
		keyboardType = KeyboardType.Number,
		imeAction = if (s.m3u) ImeAction.Next else ImeAction.Done,
		hint = stringResource(if (s.m3u) Res.string.tv_archive_days_range else Res.string.tv_archive_days_xtream_range)
	) { s.days = it }
	if (s.m3u) {
		Field(
			s.correction,
			stringResource(Res.string.tv_archive_correction),
			isError = s.parsedCorrection() == null,
			keyboardType = KeyboardType.Decimal,
			imeAction = ImeAction.Done,
			hint = stringResource(Res.string.tv_archive_correction_range)
		) { s.correction = it }
		Toggle(stringResource(Res.string.tv_archive_finished), s.finished) { s.finished = it }
	}
}

private fun CatchupMode.label(): StringResource = when (this) {
	CatchupMode.Disabled -> Res.string.tv_archive_mode_disabled
	CatchupMode.Default -> Res.string.tv_archive_mode_default
	CatchupMode.Append -> Res.string.tv_archive_mode_append
	CatchupMode.Shift -> Res.string.tv_archive_mode_shift
	CatchupMode.Flussonic -> Res.string.tv_archive_mode_flussonic
	CatchupMode.FlussonicTs -> Res.string.tv_archive_mode_flussonic_ts
	CatchupMode.Xtream -> Res.string.tv_archive_mode_xtream
}

@Composable
private fun Toggle(
	label: String,
	checked: Boolean,
	switch: Boolean = false,
	summary: String? = null,
	onChange: (Boolean) -> Unit
) {
	val shape = MaterialTheme.shapes.large
	ListItem(
		supportingContent = summary?.let { { Text(it) } },
		colors = ListItemDefaults.colors(containerColor = Color.Transparent),
		trailingContent = { if (switch) Switch(checked, null) else Checkbox(checked, null) },
		modifier =
			Modifier
				.focusRing(shape)
				.clip(shape)
				.toggleable(checked, role = if (switch) Role.Switch else Role.Checkbox, onValueChange = onChange)
	) { Text(label) }
}

private fun addedUrls() = TvMediaProvider.sources.value.mapNotNullTo(HashSet()) { (it as? TvSource.M3u)?.url }

@Composable
private fun IptvOrgForm(onCancel: () -> Unit, onSaved: () -> Unit) {
	var kind by rememberSaveable(
		stateSaver = Saver(save = { it.ordinal }, restore = { IptvOrg.Kind.entries[it] })
	) { mutableStateOf(IptvOrg.Kind.Country) }
	var filter by rememberSaveable { mutableStateOf("") }
	var attempt by remember(kind) { mutableIntStateOf(0) }
	val selected =
		rememberSaveable(
			saver =
				listSaver<SnapshotStateMap<String, IptvOrg.Item>, Any>(
					save = { map -> map.values.flatMap { listOf(it.kind.ordinal, it.code, it.name) } },
					restore = { flat ->
						mutableStateMapOf<String, IptvOrg.Item>().apply {
							for (i in flat.indices step 3) {
								val item = IptvOrg.Item(IptvOrg.Kind.entries[flat[i] as Int], flat[i + 1] as String, flat[i + 2] as String)
								put("${item.kind.ordinal}:${item.code}", item)
							}
						}
					}
				)
		) { mutableStateMapOf() }
	val items by produceState<Result<List<IptvOrg.Item>>?>(null, kind, attempt) {
		value = null
		value = runCatching { IptvOrg.list(kind) }
	}
	val added = remember { addedUrls() }
	Column(Modifier.fillMaxSize().imePadding()) {
		Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = FORM_MAX_WIDTH).fillMaxWidth().weight(1f)) {
			PrimaryTabRow(kind.ordinal) {
				IptvOrg.Kind.entries.forEach { k ->
					Tab(k == kind, {
						kind = k
					}, text = { Text(stringResource(k.title), maxLines = 1, overflow = TextOverflow.Ellipsis) })
				}
			}
			Box(Modifier.padding(16.dp, 8.dp)) {
				Field(filter, stringResource(Res.string.tv_search), imeAction = ImeAction.Search) { filter = it }
			}
			Box(Modifier.fillMaxWidth().weight(1f)) {
				val r = items
				val filtered =
					remember(r, filter) {
						val q = filter.trim()
						r?.getOrNull()?.let { list -> if (q.isEmpty()) list else list.filter { it.name.contains(q, true) } }
					}
				when {
					r == null -> {
						CircularProgressIndicator(Modifier.align(Alignment.Center))
					}

					r.isFailure -> {
						Column(
							Modifier.fillMaxSize().padding(24.dp),
							Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
							Alignment.CenterHorizontally
						) {
							Text(
								errorMessage(r.exceptionOrNull()),
								color = MaterialTheme.colorScheme.error,
								textAlign = TextAlign.Center
							)
							TextButton({ attempt++ }) { Text(stringResource(Res.string.player_retry)) }
						}
					}

					filtered!!.isEmpty() -> {
						Text(
							stringResource(Res.string.search_empty),
							Modifier.align(Alignment.Center).padding(16.dp),
							color = MaterialTheme.colorScheme.onSurfaceVariant
						)
					}

					else -> {
						val shape = MaterialTheme.shapes.large
						LazyColumn(Modifier.fillMaxSize()) {
							items(filtered, key = { it.code }) { i ->
								val k = "${i.kind.ordinal}:${i.code}"
								val new = i.url !in added
								val sel = !new || k in selected
								ListItem(
									leadingContent = { Checkbox(sel, null, enabled = new) },
									modifier =
										Modifier
											.padding(horizontal = 12.dp, vertical = 2.dp)
											.focusRing(shape)
											.clip(shape)
											.toggleable(sel, new, Role.Checkbox) { if (it) selected[k] = i else selected.remove(k) }
								) { Text(i.name) }
							}
						}
					}
				}
			}
		}
		ActionBar {
			SecondaryAction(stringResource(Res.string.folders_pick_cancel), Icons.Filled.Close, onCancel)
			val count = selected.size
			PrimaryAction("${stringResource(Res.string.tv_save)} ($count)", Icons.Filled.Check, {
				val id = TvMediaProvider.newId()
				// Checked again: a repeated tap while the form is closing.
				val urls = addedUrls()
				TvMediaProvider.add(
					*selected.values
						.filter { it.url !in urls }
						.mapIndexed { n, i ->
							TvSource.M3u("$id-$n", "iptv-org: ${i.name}", i.url, emptyList())
						}.toTypedArray()
				)
				onSaved()
			}, count > 0)
		}
	}
}
