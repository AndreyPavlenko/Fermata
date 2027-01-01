package me.aap.fermata.addons.browser.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.serialization.json.Json
import me.aap.fermata.addons.browser.ui.Bookmark
import me.aap.fermata.core.prefs.browserPrefs
import me.aap.fermata.web.WebEngine
import me.aap.fermata.web.WebSession

private var openTabs by browserPrefs({
	emptyList<Bookmark>()
}, { Json.decodeFromString<List<Bookmark>>(it) }, { Json.encodeToString(it) })
private var activeTab by browserPrefs(0)
private var desktopSites by browserPrefs(false)

private val webUrl = Regex("^(https?://|about:).*", RegexOption.IGNORE_CASE)
private val host = Regex("^(localhost|[^\\s/.]+(\\.[^\\s/.]+)+)(:\\d+)?(/\\S*)?$", RegexOption.IGNORE_CASE)

/** Treats [input] as a web address when it looks like one, and as a search otherwise. */
fun toWebUrl(input: String): String {
	val text = input.trim()
	return when {
		webUrl.matches(text) -> text
		host.matches(text) -> "https://$text"
		else -> "https://duckduckgo.com/?q=${text.encodeURLParameter()}"
	}
}

class BrowserTabs(private val engine: WebEngine) {
	val tabs = mutableStateListOf<WebSession>()
	var active by mutableStateOf<WebSession?>(null)
	var showTabs by mutableStateOf(false)

	/** Tabs past their start screen. Web state can't tell: desktop sessions only load once displayed. */
	val started = mutableStateListOf<WebSession>()

	/** Tabs the user knows about: a sole unstarted tab is only the placeholder behind the start screen. */
	val listed: List<WebSession> get() = tabs.singleOrNull()?.takeIf { it !in started }?.let { emptyList() } ?: tabs

	/** Applies to all tabs, but reloads only the active one: the others may hold unsaved input. */
	var desktopMode
		get() = desktopSites
		set(v) {
			if (desktopSites == v) return
			desktopSites = v
			tabs.forEach { it.desktopMode = v }
			active?.takeIf { it in started && it !in unloaded }?.reload()
		}

	private val unloaded = HashSet<WebSession>()
	private var restored = false

	fun open(): WebSession = engine.createSession().also {
		it.desktopMode = desktopMode
		tabs += it
		active = it
	}

	/** Fills an empty tab list: with the saved tabs after a restart, or with a blank tab. */
	fun openInitial() {
		val saved = if (restored) emptyList() else openTabs
		restored = true
		if (saved.isEmpty()) {
			open()
			return
		}
		saved.forEach { (url, title) ->
			val tab = open()
			tab.preset(url, title)
			started += tab
			unloaded += tab
		}
		active = tabs.getOrNull(activeTab) ?: tabs.first()
	}

	/** Loads a restored [tab] on its first display, so that restarting does not load every saved page. */
	fun resume(tab: WebSession) {
		if (unloaded.remove(tab)) tab.load(tab.state.value.url)
	}

	/** Keeps the saved tabs current until cancelled. Tabs without a page are not saved. */
	@OptIn(ExperimentalCoroutinesApi::class)
	suspend fun persist() = snapshotFlow { tabs.toList() to active }
		.flatMapLatest { (list, current) ->
			combine(list.map(WebSession::state)) { states ->
				val open = list.indices.filter { states[it].url.isNotEmpty() }
				open.map { Bookmark(states[it].url, states[it].title) } to
					open
						.indexOf(list.indexOf(current))
						.coerceAtLeast(0)
			}
		}.distinctUntilChanged()
		.collect { (saved, index) ->
			openTabs = saved
			activeTab = index
		}

	fun load(tab: WebSession, url: String) {
		if (tab !in started) started += tab
		tab.load(url)
	}

	/** Shows [url] in a new active tab, or in the blank placeholder; restores the saved tabs first if still pending. */
	fun show(url: String) {
		if (tabs.isEmpty()) openInitial()
		load(active?.takeIf { it !in started } ?: open(), url)
		showTabs = false
	}

	fun close(tab: WebSession) {
		val index = tabs.indexOf(tab)
		if (index < 0) return
		tabs.removeAt(index)
		started -= tab
		unloaded -= tab
		tab.close()
		if (active === tab) active = tabs.getOrNull(index) ?: tabs.lastOrNull()
	}

	/** Leaves page fullscreen or the tab overview, or steps back in the page history; false when none applies. */
	fun back(): Boolean {
		active?.takeIf { it.state.value.fullscreen }?.let {
			it.exitFullscreen()
			return true
		}
		if (showTabs) {
			showTabs = false
			return true
		}
		val tab = active?.takeIf { it.state.value.canGoBack } ?: return false
		tab.back()
		return true
	}

	fun closeAll() {
		tabs.forEach(WebSession::close)
		tabs.clear()
		started.clear()
		unloaded.clear()
		active = null
	}
}
