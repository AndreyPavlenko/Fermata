package me.aap.fermata.addons.search.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.nav_search
import fermata.shared.generated.resources.search_empty
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import me.aap.fermata.addon.SearchProvider
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.Media
import me.aap.fermata.ui.component.ActionBar
import me.aap.fermata.ui.component.FermataTopBar
import me.aap.fermata.ui.component.MediaRow
import me.aap.fermata.ui.component.PrimaryAction
import me.aap.fermata.ui.component.SearchField
import me.aap.fermata.ui.component.mediaCount
import org.jetbrains.compose.resources.stringResource

/** App-scoped, so the query and results survive switching launchers. */
internal class SearchModel : ViewModel() {
	/** Id of the selected provider. */
	var selected by mutableStateOf<String?>(null)
		private set
	var text by mutableStateOf("")
	val results = mutableStateListOf<Media>()
	var running by mutableStateOf(false)
		private set
	var searched by mutableStateOf(false)
		private set
	private var job: Job? = null

	fun select(p: SearchProvider) {
		if (p.id == selected) return
		selected = p.id
		reset()
	}

	fun search(p: SearchProvider) {
		reset()
		searched = true
		running = true
		val j =
			viewModelScope.launch {
				try {
					p.search(text).take(LIMIT).collect(results::add)
				} catch (e: Exception) {
					if (e is CancellationException) throw e
					Log.w(e) { "Search failed: ${p.id}" }
				}
			}
		job = j
		j.invokeOnCompletion { if (job === j) running = false }
	}

	/** Interrupts a running search. */
	fun stop() {
		if (running) reset()
	}

	private fun reset() {
		job?.cancel()
		job = null
		running = false
		searched = false
		results.clear()
	}
}

private const val LIMIT = 100

@Composable
internal fun SearchScreen(
	providers: StateFlow<List<SearchProvider>>,
	query: MutableStateFlow<String?>,
	onOpen: (Media) -> Unit
) {
	val vm = viewModel { SearchModel() }
	val all by providers.collectAsState()
	val provider = all.firstOrNull { it.id == vm.selected } ?: all.firstOrNull()
	DisposableEffect(vm) { onDispose(vm::stop) }
	LaunchedEffect(vm) {
		query.filterNotNull().collect { q ->
			val p = providers.first { it.isNotEmpty() }.let { ps -> ps.firstOrNull { it.id == vm.selected } ?: ps.first() }
			query.value = null
			vm.select(p)
			vm.text = q
			vm.search(p)
		}
	}
	Column(Modifier.fillMaxSize().imePadding()) {
		FermataTopBar(stringResource(Res.string.nav_search), count = mediaCount(vm.results.takeIf { vm.searched }))
		if (vm.running) LinearProgressIndicator(Modifier.fillMaxWidth())
		BoxWithConstraints {
			LazyColumn(Modifier.fillMaxSize()) {
				item {
					Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
						Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
							all.forEach { p -> FilterChip(p === provider, { vm.select(p) }, { Text(p.title) }) }
						}
						if (provider != null) {
							val search = { vm.search(provider) }
							SearchField(vm.text, Res.string.nav_search, search) { vm.text = it }
							provider.Filters(search)
							ActionBar {
								PrimaryAction(stringResource(Res.string.nav_search), Icons.Filled.Search, search)
							}
						}
					}
				}
				if (vm.searched && !vm.running && vm.results.isEmpty()) {
					item {
						Text(
							stringResource(Res.string.search_empty),
							Modifier.padding(16.dp),
							color = MaterialTheme.colorScheme.onSurfaceVariant
						)
					}
				}
				items(vm.results) { r -> MediaRow(r, false, { onOpen(r) }, wide = maxWidth >= 600.dp) }
			}
		}
	}
}
