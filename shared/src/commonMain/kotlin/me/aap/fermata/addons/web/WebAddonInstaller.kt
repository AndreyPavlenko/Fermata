package me.aap.fermata.addons.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.navigation3.runtime.EntryProviderScope
import fermata.shared.generated.resources.Res
import fermata.shared.generated.resources.addons_id_taken
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.PolymorphicModuleBuilder
import kotlinx.serialization.modules.subclass
import me.aap.fermata.addon.Addon
import me.aap.fermata.addon.AddonInstaller
import me.aap.fermata.addon.AddonManager
import me.aap.fermata.addons.web.WebAddonSource.CUSTOM
import me.aap.fermata.addons.web.WebAddonSource.FOLDER
import me.aap.fermata.addons.web.WebAddonSource.INSTALLED
import me.aap.fermata.addons.web.data.GitHub
import me.aap.fermata.addons.web.data.IncompatibleAddonException
import me.aap.fermata.addons.web.data.InstalledFiles
import me.aap.fermata.addons.web.data.MANIFEST
import me.aap.fermata.addons.web.data.MAX_CACHED
import me.aap.fermata.addons.web.data.RateLimitException
import me.aap.fermata.addons.web.data.RepoAddon
import me.aap.fermata.addons.web.data.RepoFile
import me.aap.fermata.addons.web.data.WEB_ADDON_API
import me.aap.fermata.addons.web.data.WebAddonManifest
import me.aap.fermata.addons.web.data.WebAddonTool
import me.aap.fermata.addons.web.data.isSafePath
import me.aap.fermata.addons.web.data.parseManifest
import me.aap.fermata.addons.web.data.unzip
import me.aap.fermata.addons.web.ui.ConsentDialog
import me.aap.fermata.addons.web.ui.WebAddonCatalogScreen
import me.aap.fermata.addons.web.ui.WebAddonEditScreen
import me.aap.fermata.addons.web.ui.WebAddonReposScreen
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.prefs.Codec
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.secrets.adopt
import me.aap.fermata.core.secrets.secrets
import me.aap.fermata.core.util.Log
import me.aap.fermata.core.util.http
import me.aap.fermata.nav.Navigator
import me.aap.fermata.nav.Route
import me.aap.fermata.ui.component.FolderPickerRoute
import me.aap.fermata.ui.component.FolderPickerScreen
import me.aap.fermata.ui.component.isXmlIcon
import okio.Path
import okio.Path.Companion.toPath
import org.jetbrains.compose.resources.getString

private const val MAX_SIZE = 20L * 1024 * 1024
private const val MAX_FILES = 64
private const val ORIGIN = ".origin.json"
private const val DAY = 86_400_000L

enum class RepoEntryState { NOT_INSTALLED, INSTALLED, UPDATE }

/**
 * An installable addon; [state] is as of the check; [old]: the manifest it updates or replaces;
 * [widens]: it asks for more than [old], see [widensPermissions].
 */
sealed class InstallEntry(val manifest: WebAddonManifest, val state: RepoEntryState, val old: WebAddonManifest?) {
	val widens = old != null && widensPermissions(old, manifest)

	/** Installing asks the user first, see [ConsentDialog]. */
	open val needsConsent get() = state == RepoEntryState.NOT_INSTALLED || widens
}

/** An addon of a repository. */
class RepoEntry internal constructor(
	manifest: WebAddonManifest,
	state: RepoEntryState,
	old: WebAddonManifest?,
	internal val src: RepoAddon,
	internal val token: String?
) : InstallEntry(manifest, state, old) {
	val key get() = "${src.repo}/${src.path}"
	val icon = manifest.iconRef { GitHub.read(src, it, token, cache = true) }
}

/**
 * A validated addon zip; [replaced]: the installed addon it replaces, so always asks first;
 * [wipe]: [replaced] is of a repository, whose data is wiped.
 */
class ZipEntry internal constructor(
	private val installer: WebAddonInstaller,
	manifest: WebAddonManifest,
	internal val replaced: WebAddon?,
	internal val files: Map<String, ByteArray>
) : InstallEntry(
	manifest,
	if (replaced ==
		null
	) {
		RepoEntryState.NOT_INSTALLED
	} else {
		RepoEntryState.UPDATE
	},
	replaced?.manifest
),
	AddonInstaller.PendingAddon {
	internal val wipe = replaced?.origin != null

	override val needsConsent get() = true

	override suspend fun install() {
		installer.install(this)
	}

	@Composable
	override fun Consent(onDismiss: () -> Unit, onConfirm: () -> Unit) = ConsentDialog(this, onDismiss, onConfirm)
}

/** Null `id` creates a custom addon. */
@Serializable
data class WebAddonEditRoute(val id: String? = null) : Route

@Serializable
data class WebAddonFolderRoute(val path: String? = null) : Route

/** The addons of the repositories. */
@Serializable
data object WebAddonCatalogRoute : Route

/** The repositories. */
@Serializable
data object WebAddonReposRoute : Route

/** `icon.<ext>` of a custom addon icon; null if not PNG, JPEG or vector XML. */
internal fun iconExt(b: ByteArray) = when {
	isXmlIcon(b) -> "xml"

	b.size > 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() &&
		b[3] == 'G'.code.toByte() -> "png"

	b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "jpg"

	else -> null
}

/** Whether [new] asks for more than [old]: origins, hosts, permissions, pages, tools, tool confirmations or handlers, or contributions. */
fun widensPermissions(old: WebAddonManifest, new: WebAddonManifest): Boolean {
	val tools = old.tools.associateBy(WebAddonTool::name)
	return !old.site
		?.origins
		.orEmpty()
		.containsAll(new.site?.origins.orEmpty()) ||
		!old.hosts.containsAll(new.hosts) ||
		!old.permissions.containsAll(new.permissions) ||
		!old.links.containsAll(new.links) ||
		(old.background.isEmpty() && new.background.isNotEmpty()) ||
		(old.app == null && new.app != null) ||
		new.tools.any { t ->
			tools[t.name]?.let { (it.confirm && !t.confirm) || (it.handler == null && t.handler != null) }
				?: true
		} ||
		(new.media != null && old.media == null) ||
		(new.search != null && old.search == null) ||
		(new.home != null && old.home == null) ||
		(new.home?.refresh != null && new.home.refresh != old.home?.refresh)
}

/**
 * Loads the JS addons; for the same id: the [folder] one, else the custom one (`configDir/custom-addons/<id>/`),
 * else the installed one (`configDir/addons/<id>/`).
 */
class WebAddonInstaller(internal val manager: AddonManager) : AddonInstaller {
	private val dir get() = getPlatform().configDirPath / "addons"
	private val customDir get() = getPlatform().configDirPath / "custom-addons"

	/** Outlives the folder picker screen, which is popped on confirm. */
	private val scope = MainScope()
	private val _folder = MutableStateFlow(appPrefs.get(FOLDER_KEY, Codec.string.decode)?.toPath())
	override val folder = _folder.asStateFlow()
	override val createRoute: Route = WebAddonEditRoute()
	override val folderPickerRoute: Route = WebAddonFolderRoute()
	override val catalogRoute: Route = WebAddonCatalogRoute
	override val reposRoute: Route = WebAddonReposRoute

	/** See [locked]. */
	private val lock = Mutex()
	private val _repos = MutableStateFlow(appPrefs.get(REPOS_KEY, Codec.stringList.decode) ?: listOf(DEFAULT_REPO))
	private val _pending = MutableStateFlow(appPrefs.get(PENDING_KEY, Codec.stringList.decode).orEmpty().toSet())

	/** The ids of the addons whose update [autoUpdate] skipped as it [widens][RepoEntry.widens]; kept until updated or gone. */
	val pending = _pending.asStateFlow()

	init {
		// Migrates the plaintext tokens of the older versions.
		appPrefs.get(TOKENS_KEY) { Json.decodeFromString<Map<String, String>>(it) }?.let { m ->
			if (m.all { (r, t) -> secrets.adopt("$TOKEN_ID$r", t) }) appPrefs.set<String>(TOKENS_KEY, null) { it }
		}
	}

	/** GitHub repositories `owner/name`. */
	val repos = _repos.asStateFlow()

	override fun PolymorphicModuleBuilder<Route>.routes() {
		subclass(WebAddonRoute::class, WebAddonRoute.serializer())
		subclass(WebAddonSettingsRoute::class, WebAddonSettingsRoute.serializer())
		subclass(WebAddonEditRoute::class, WebAddonEditRoute.serializer())
		subclass(WebAddonFolderRoute::class, WebAddonFolderRoute.serializer())
		subclass(WebAddonCatalogRoute::class, WebAddonCatalogRoute.serializer())
		subclass(WebAddonReposRoute::class, WebAddonReposRoute.serializer())
	}

	override fun kind(a: Addon) = if (a is WebAddon) "Web addon" else null

	override fun canUninstall(a: Addon) = a is WebAddon && (a.source == INSTALLED || a.source == CUSTOM)

	override fun editRoute(a: Addon) = if (a is WebAddon && a.source == CUSTOM) WebAddonEditRoute(a.id) else null

	override fun EntryProviderScope<Route>.screens(nav: Navigator) {
		entry<WebAddonEditRoute> { r ->
			val a = r.id?.let { id -> manager.all.value.firstOrNull { it.id == id } as? WebAddon }
			if (r.id != null && a == null) {
				LaunchedEffect(r) { nav.back() }
			} else {
				WebAddonEditScreen(a, nav::back) { m, script, icon ->
					if (a == null) require(manager.all.value.none { it.id == m.id }) { getString(Res.string.addons_id_taken, m.id) }
					saveCustom(m, script, icon)
					nav.back()
				}
			}
		}
		entry<WebAddonFolderRoute> { r ->
			FolderPickerScreen(
				FolderPickerRoute(r.path),
				{ target ->
					val next = WebAddonFolderRoute((target as? FolderPickerRoute)?.path)
					if (nav.currentStack?.lastOrNull() is WebAddonFolderRoute) nav.replaceTop(next) else nav.push(next)
				},
				nav::back
			) { path ->
				scope.launch {
					runCatching {
						setFolder(
							path.toPath()
						)
					}.onFailure { Log.e(it) { "Failed to set the addons folder" } }
				}
				nav.pop()
			}
		}
		entry<WebAddonCatalogRoute> { WebAddonCatalogScreen(this@WebAddonInstaller, nav::back) }
		entry<WebAddonReposRoute> { WebAddonReposScreen(this@WebAddonInstaller, nav::back) }
	}

	/** Without the ids of the other addons. */
	fun load(): List<WebAddon> {
		val reserved = reserved()
		return (folder.value?.let { scan(it, FOLDER) }.orEmpty() + scan(customDir, CUSTOM) + scan(dir, INSTALLED))
			.filter { it.id !in reserved }
			.distinctBy(WebAddon::id)
	}

	/** Downloads and validates the zip at [url], at most [MAX_SIZE]. */
	override suspend fun read(url: String): ZipEntry {
		require(url.startsWith("https://")) { "Not an https URL: $url" }
		return read(
			http.prepareGet(url).execute { r ->
				require(r.status.isSuccess()) { "HTTP ${r.status.value}" }
				require((r.contentLength() ?: 0) <= MAX_SIZE) { "Too big" }
				r
					.bodyAsChannel()
					.readBuffer(MAX_SIZE + 1)
					.readByteArray()
					.also { require(it.size <= MAX_SIZE) { "Too big" } }
			}
		)
	}

	override suspend fun read(zip: ByteArray): ZipEntry {
		val reserved = reserved()
		val (m, files) =
			withContext(Dispatchers.IO) {
				val files = LinkedHashMap<String, ByteArray>()
				unzip(zip, MAX_SIZE) { name, data ->
					files[name] = data
					require(files.size <= MAX_FILES) { "Too many files in the zip" }
				}
				val m = parseManifest(files[MANIFEST]?.decodeToString() ?: throw IllegalArgumentException("No $MANIFEST"))
				require(m.id !in reserved) { "Reserved addon id: ${m.id}" }
				require(files.keys.all(::isSafePath)) { "Invalid file path in the zip" }
				require(m.paths.all(files::containsKey)) { "Missing addon file" }
				m to files
			}
		// Only an installed one is replaced: a folder or custom one shadows it.
		return ZipEntry(
			this,
			m,
			manager.all.value.firstOrNull {
				it.id == m.id && it is WebAddon && it.source == INSTALLED
			} as WebAddon?,
			files
		)
	}

	/** Replaces the addon with its id; the data of a [wiped][ZipEntry.wipe] one is dropped first. */
	suspend fun install(e: ZipEntry): Addon {
		val id = e.manifest.id
		if (e.wipe) {
			locked {
				e.replaced?.let {
					manager.remove(it)
					wipe(it.manifest)
				}
			}
		}
		return write(dir, id, e.files)
	}

	/** Throws IllegalArgumentException with the reason if [input] is not `owner/name` or `https://github.com/owner/name`, [token] is invalid, or [input] is added. */
	fun addRepo(input: String, token: String?) {
		val r = GitHub.repoOf(input)
		val t = GitHub.tokenOf(token)
		require(_repos.value.none { it.equals(r, ignoreCase = true) }) { "$r is already added" }
		setRepos(_repos.value + r)
		if (t != null) secrets["$TOKEN_ID$r"] = t
	}

	fun removeRepo(repo: String) {
		setRepos(_repos.value - repo)
		secrets["$TOKEN_ID$repo"] = null
	}

	private fun token(repo: String) = secrets["$TOKEN_ID$repo"]

	private fun setRepos(l: List<String>) {
		_repos.value = l
		appPrefs.set(REPOS_KEY, l, Codec.stringList.encode)
	}

	/** The installable addons of [repo], in its order; the others, and the ones failing to load, are skipped. */
	suspend fun addons(repo: String) = coroutineScope {
		GitHub
			.addons(repo, token(repo))
			.map { async { entry(it) } }
			.awaitAll()
			.filterNotNull()
	}

	/** The update of [a], null if [a] is not from a listed repository, is gone from it or is up to date. */
	suspend fun updateOf(a: WebAddon): RepoEntry? {
		val o = a.origin ?: return null
		val repo = repos.value.firstOrNull { it.equals(o.repo, ignoreCase = true) } ?: return null
		return GitHub
			.addons(repo, token(repo))
			.firstOrNull {
				it.path == o.path && it.sha != o.sha
			}?.let { entry(it) }
			?.takeIf {
				it.state ==
					RepoEntryState.UPDATE
			}
	}

	/** Installs or updates [e] with its [ORIGIN], replacing the addon with its id; an update of an addon uninstalled meanwhile fails. */
	suspend fun install(e: RepoEntry): Addon {
		val a = e.src
		val files =
			coroutineScope {
				a.files.keys
					.map { p -> async { p to GitHub.read(a, p, e.token) } }
					.awaitAll()
			}.toMap()
		return write(
			dir,
			a.id,
			files + (ORIGIN to Json.encodeToString(WebAddonOrigin(a.repo, a.path, a.sha)).encodeToByteArray()),
			e.state == RepoEntryState.UPDATE
		).also { setPending(a.id, false) }
	}

	private fun setPending(id: String, on: Boolean) {
		if (on == (id in _pending.value)) return
		appPrefs.set(PENDING_KEY, _pending.updateAndGet { if (on) it + id else it - id }.toList(), Codec.stringList.encode)
	}

	/**
	 * Once a day, in the background, updates the addons installed from repositories; failures are logged.
	 * An update that [widens][RepoEntry.widens] is left [pending] for the user to approve.
	 */
	fun autoUpdate() {
		// Runs after the start, so it may restart an addon already in use; accepted, as the user rarely acts this early.
		val now = Clock.System.now().toEpochMilliseconds()
		if (now - (appPrefs.get(UPDATE_KEY, Codec.long.decode) ?: 0L) < DAY) return
		scope.launch {
			val addons = manager.all.value.filterIsInstance<WebAddon>()
			var failed = false
			addons.forEach { a ->
				try {
					val u = updateOf(a)
					setPending(a.id, u?.widens == true)
					if (u != null && !u.widens) install(u)
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					failed = true
					Log.e(e) { "Failed to update the addon ${a.id}" }
				}
			}
			if (!failed) appPrefs.set(UPDATE_KEY, now, Codec.long.encode)
		}
	}

	/** Null if this host cannot install [a]: over the limits, invalid, incompatible, of a built-in addon id or failing to load. */
	private suspend fun entry(a: RepoAddon): RepoEntry? {
		val src = "${a.repo}/${a.path}"
		if (a.files.size > MAX_FILES || a.files.values.sumOf(RepoFile::size) > MAX_SIZE || !a.files.keys.all(::isSafePath) ||
			a.id in reserved()
		) {
			Log.w { "Skipping $src: too big, an invalid file name or a reserved id" }
			return null
		}
		val t = token(a.repo)
		val m =
			try {
				parseManifest(GitHub.read(a, MANIFEST, t, cache = true).decodeToString())
			} catch (e: Exception) {
				if (e is CancellationException || e is RateLimitException) throw e
				if (e !is IncompatibleAddonException) Log.w(e) { "Skipping $src" }
				return null
			}
		if (m.id != a.id || !m.paths.all(a.files::containsKey) ||
			m.icon?.let { a.files.getValue(it).size > MAX_CACHED } == true
		) {
			Log.w { "Skipping $src: not the folder id, a missing file or a too big icon" }
			return null
		}
		val cur = manager.all.value.firstOrNull { it.id == m.id } as? WebAddon
		val state =
			when {
				cur == null -> RepoEntryState.NOT_INSTALLED

				cur.origin.let {
					it != null && it.repo.equals(a.repo, ignoreCase = true) && it.path == a.path && it.sha != a.sha
				} -> RepoEntryState.UPDATE

				else -> RepoEntryState.INSTALLED
			}
		return RepoEntry(m, state, cur?.manifest?.takeIf { state == RepoEntryState.UPDATE }, a, t)
	}

	/** Validates [m] and saves it with the [site][WebAddonManifest.site] [script] and [icon] to `custom-addons/<id>/`, replacing the custom addon with its id. */
	suspend fun saveCustom(m: WebAddonManifest, script: String, icon: ByteArray?): Addon {
		val iconFile = icon?.let { "icon." + requireNotNull(iconExt(it)) { "Unsupported icon" } to it }
		val text =
			Json.encodeToString(
				m.copy(api = WEB_ADDON_API, icon = iconFile?.first, site = m.site?.copy(scripts = listOf(SCRIPT)))
			)
		parseManifest(text)
		val files =
			mapOf(MANIFEST to text.encodeToByteArray(), SCRIPT to script.encodeToByteArray()) + listOfNotNull(iconFile)
		return write(customDir, m.id, files)
	}

	override suspend fun uninstall(a: Addon) {
		if (!canUninstall(a)) return
		val m = (a as WebAddon).manifest
		locked {
			withContext(Dispatchers.IO) {
				getPlatform().fileSystem.deleteRecursively((if (a.source == CUSTOM) customDir else dir) / a.id)
			}
			reconcile { false }
			// Kept for the addon of another source with this id, e.g. the installed one under a removed custom one.
			if (manager.all.value.none { it.id == a.id }) wipe(m)
		}
		setPending(a.id, false)
	}

	/** Drops the secrets, the prefs (settings, storage, home, page; see AddonContext.prefs) and the origin data of the stopped addon [m]. */
	private suspend fun wipe(m: WebAddonManifest) {
		withContext(Dispatchers.IO) {
			m.settings.forEach { if (it.type == "secret") secrets[m.secretId(it.key)] = null }
			getPlatform().fileSystem.delete(dir / "${m.id}.cfg")
		}
		// The site origins are shared with the browser, so kept.
		manager.web.clearOrigin(addonOrigin(m.id))
	}

	override suspend fun setFolder(dir: Path?) {
		appPrefs.set(FOLDER_KEY, dir?.toString(), Codec.string.encode)
		_folder.value = dir
		reload()
	}

	override suspend fun reload() = locked { reconcile { it.source == FOLDER } }

	private fun reserved() = manager.all.value
		.filterNot { it is WebAddon }
		.map(Addon::id)
		.toSet()

	/**
	 * Under [lock]: concurrent writes would share the temp folder, a late [reconcile] would apply a stale [load].
	 * Not cancellable: changed files must not stay with the old addon running.
	 */
	private suspend fun <T> locked(block: suspend () -> T) = withContext(NonCancellable) { lock.withLock { block() } }

	/** Applies [load], see [locked]; an unchanged addon is replaced, so restarted, only if [touch]. */
	private suspend fun reconcile(touch: (WebAddon) -> Boolean) {
		// shortcut: the startup load() is synchronous, a slow SAF folder delays the start; make it suspend if it matters.
		val next = withContext(Dispatchers.IO) { load() }.associateBy(WebAddon::id)
		val cur =
			manager.all.value
				.filterIsInstance<WebAddon>()
				.associateBy(WebAddon::id)
		cur.values.filter { it.id !in next }.forEach(manager::remove)
		next.values.forEach { a ->
			val old = cur[a.id]
			if (old == null || old.manifest != a.manifest || old.files != a.files || touch(a)) manager.add(a)
		}
	}

	/** Atomically replaces `parent/id` with [files] and applies it; an [update] of an addon uninstalled meanwhile fails. */
	private suspend fun write(parent: Path, id: String, files: Map<String, ByteArray>, update: Boolean = false): Addon =
		locked {
			withContext(Dispatchers.IO) {
				val fs = getPlatform().fileSystem
				val target = parent / id
				check(!update || fs.exists(target)) { "The addon $id is uninstalled" }
				val tmp = parent / ".$id.tmp"
				fs.deleteRecursively(tmp)
				try {
					files.forEach { (name, data) ->
						val p = tmp / name
						p.parent?.let(fs::createDirectories)
						fs.write(p) { write(data) }
					}
					fs.deleteRecursively(target)
					fs.atomicMove(tmp, target)
				} catch (e: Throwable) {
					fs.deleteRecursively(tmp)
					throw e
				}
			}
			reconcile { it.id == id }
			manager.all.value.first { it.id == id }
		}

	/** The subfolders of [dir] with a manifest; none if [dir] is unreadable, e.g. a revoked SAF folder. */
	private fun scan(dir: Path, source: WebAddonSource): List<WebAddon> {
		val fs = getPlatform().fileSystem
		val dirs =
			runCatching {
				if (!fs.exists(dir)) return emptyList()
				fs.list(dir).filter {
					!it.name.startsWith('.') && fs.metadataOrNull(it)?.isDirectory == true &&
						fs.exists(it / MANIFEST)
				}
			}.onFailure { Log.e(it) { "Failed to list the addons in $dir" } }.getOrDefault(emptyList())
		return dirs.mapNotNull { d ->
			runCatching {
				val origin =
					(d / ORIGIN).takeIf { source == INSTALLED && fs.exists(it) }?.let { p ->
						Json.decodeFromString<WebAddonOrigin>(fs.read(p) { readUtf8() })
					}
				val m = parseManifest(fs.read(d / MANIFEST) { readUtf8() })
				require(m.paths.all { fs.exists(d / it) }) { "Missing addon file" }
				WebAddon(m, InstalledFiles(d), source, origin, this)
			}.onFailure { Log.e(it) { "Skipping the addon in $d" } }
				.getOrNull()
		}
	}

	private companion object {
		const val SCRIPT = "script.js"
		const val FOLDER_KEY = "addons.folder"
		const val REPOS_KEY = "addons.repos"
		const val TOKENS_KEY = "addons.repoTokens"
		const val TOKEN_ID = "github.token/"
		const val UPDATE_KEY = "addons.updateCheck"
		const val PENDING_KEY = "addons.pendingUpdates"
		const val DEFAULT_REPO = "AndreyPavlenko/FermataAddons"
	}
}
