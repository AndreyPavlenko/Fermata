package me.aap.fermata.auto.install

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.aap.fermata.R
import me.aap.fermata.core.prefs.PrefStore
import me.aap.fermata.service.COMPANION
import org.json.JSONArray
import org.json.JSONObject

const val RELEASE_REPO = "AndreyPavlenko/Fermata"
const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L

private const val LAST_CHECK = "last_update_check_ms"
private const val AUTO_CHECK = "update_auto_check"
private const val PRERELEASE = "update_prerelease"
private const val UPDATE_DIR = "update"
private const val APK = "Fermata.apk"

/** An optional app, released as `<file>-<version>.apk`. [summary] is a string resource. */
class ExtraApp(val packageName: String, val file: String, val name: String, val summary: Int)

val EXTRA_APPS = listOf(
	ExtraApp(COMPANION, "FermataCompanion", "Fermata Companion", R.string.auto_install_companion_summary),
	ExtraApp("me.aap.fermata.mirror", "FermataMirror", "Fermata Mirror", R.string.auto_install_mirror_summary),
	ExtraApp("me.aap.fermata.mirror.fs", "FermataMirrorFS", "FS Fermata Mirror", R.string.auto_install_mirror_fs_summary)
)

/** [name] is the name of the app, [created] is the ISO 8601 UTC upload time. */
data class ReleaseInfo(
	val packageName: String,
	val name: String,
	val version: String,
	val downloadUrl: String,
	val sizeBytes: Long,
	val created: String
)

/** Check every [CHECK_INTERVAL_MS]. */
var PrefStore.autoCheck: Boolean
	get() = get(AUTO_CHECK, String::toBoolean) ?: true
	set(value) = put(AUTO_CHECK, value.takeIf { !it })

/** Offer pre-release builds too. A change makes the next check due. */
var PrefStore.prerelease: Boolean
	get() = bool(PRERELEASE)
	set(value) {
		put(PRERELEASE, value.takeIf { it })
		put<Long>(LAST_CHECK, null)
	}

private val GIT_HASH = Regex("[0-9a-f]{7,40}")

private fun String.gitHash() = substringAfterLast('-', "").takeIf(GIT_HASH::matches)

private fun String.versionParts() = removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

fun compareVersions(a: String, b: String): Int {
	val pa = a.versionParts()
	val pb = b.versionParts()
	repeat(maxOf(pa.size, pb.size)) { i ->
		val c = pa.getOrElse(i) { 0 }.compareTo(pb.getOrElse(i) { 0 })
		if (c != 0) return c
	}
	return 0
}

/** Whether [remote] is newer than [current], or is another build of the same version if both have a git hash. */
fun isUpdate(remote: String, current: String): Boolean {
	val c = compareVersions(remote, current)
	if (c != 0) return c > 0
	val a = remote.gitHash() ?: return false
	val b = current.gitHash() ?: return false
	// The length of an abbreviated hash depends on the clone.
	return !a.startsWith(b) && !b.startsWith(a)
}

/** The version in the name of a release APK, with the optional label and git hash, or null if not of [app] for [abi]. */
fun assetVersion(assetName: String, app: String, abi: String?): String? =
	Regex("""$app-v?(\d+\.\d+\.\d+(?:-[\w.]+)*)${abi?.let { Regex.escape("-$it") }.orEmpty()}\.apk""")
		.matchEntire(assetName)?.groupValues?.get(1)

private fun List<ReleaseInfo>.newest() =
	maxWithOrNull(Comparator<ReleaseInfo> { a, b -> compareVersions(a.version, b.version) }.thenBy { it.created })

/**
 * The newest of [builds] if it is an update. Of the same version, only the last uploaded one is considered:
 * otherwise a release and a pre-release would be offered in turn.
 */
fun selectUpdate(builds: List<ReleaseInfo>, currentVersion: String): ReleaseInfo? =
	builds.newest()?.takeIf { isUpdate(it.version, currentVersion) }

private fun open(url: String): HttpURLConnection {
	if (!url.startsWith("https://")) throw IOException("Not HTTPS: $url")
	return (URI(url).toURL().openConnection() as HttpURLConnection).apply {
		connectTimeout = 15_000
		readTimeout = 30_000
		setRequestProperty("User-Agent", "Fermata")
	}
}

private inline fun <T> HttpURLConnection.fetch(block: HttpURLConnection.() -> T): T = try {
	if (responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP $responseCode: $url")
	block()
} finally {
	disconnect()
}

private fun JSONArray.objects(): List<JSONObject> = List(length(), ::getJSONObject)

/** The files of the latest release, or of all recent ones if [pre]. */
private fun fetchAssets(pre: Boolean): List<JSONObject> {
	// The latest release is never a pre-release.
	val json =
		open("https://api.github.com/repos/$RELEASE_REPO/releases${if (pre) "" else "/latest"}").run {
			setRequestProperty("Accept", "application/vnd.github+json")
			fetch { inputStream.bufferedReader().use { it.readText() } }
		}
	return JSONArray(if (pre) json else "[$json]").objects().flatMap { it.getJSONArray("assets").objects() }
}

private fun List<JSONObject>.builds(pkg: String, name: String, file: String, abi: String? = null) = mapNotNull {
	val version = assetVersion(it.getString("name"), file, abi) ?: return@mapNotNull null
	ReleaseInfo(
		pkg,
		name,
		version,
		it.getString("browser_download_url"),
		it.optLong("size"),
		it.getString("created_at")
	)
}

/** Also if Fermata was [updated] since the [last] check: that restarts it and loses the found updates of other apps. */
fun isCheckDue(auto: Boolean, now: Long, last: Long, updated: Long) =
	auto && (now - last !in 0 until CHECK_INTERVAL_MS || last <= updated)

/** The newest build of [app], installed or not. Fails if there is none. */
suspend fun findRelease(app: ExtraApp, prefs: PrefStore): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
	runCatching {
		fetchAssets(prefs.prerelease).builds(app.packageName, app.name, app.file).newest()
			?: throw IOException("${app.name} is not in the latest release")
	}
}

/**
 * The updates of Fermata and of the installed [EXTRA_APPS]. Empty if the check is not due, see [isCheckDue], unless
 * [force].
 */
suspend fun checkForUpdates(context: Context, prefs: PrefStore, force: Boolean = false): Result<List<ReleaseInfo>> =
	withContext(Dispatchers.IO) {
		runCatching {
			val now = System.currentTimeMillis()
			val last = prefs.get(LAST_CHECK, String::toLongOrNull) ?: 0L
			if (!force && !isCheckDue(prefs.autoCheck, now, last, lastUpdateTime(context))) {
				return@runCatching emptyList()
			}
			val assets = fetchAssets(prefs.prerelease)
			prefs.put(LAST_CHECK, now)

			fun update(pkg: String, builds: List<ReleaseInfo>) = installedVersion(context, pkg)?.let { selectUpdate(builds, it) }

			val self = context.packageName
			val own = Build.SUPPORTED_ABIS.firstNotNullOfOrNull { abi ->
				assets.builds(self, "Fermata", "Fermata", abi).ifEmpty { null }
			}
			listOfNotNull(own?.let { update(self, it) }) +
				EXTRA_APPS.mapNotNull { update(it.packageName, assets.builds(it.packageName, it.name, it.file)) }
		}
	}

private fun updateDir(context: Context) = File(context.cacheDir, UPDATE_DIR)

@Suppress("DEPRECATION")
private fun PackageManager.archiveInfo(apk: File, flags: Int): PackageInfo? = if (Build.VERSION.SDK_INT >= 33) {
	getPackageArchiveInfo(apk.path, PackageManager.PackageInfoFlags.of(flags.toLong()))
} else {
	getPackageArchiveInfo(apk.path, flags)
}

/** An app that is not installed must have the signature of Fermata. */
@Suppress("DEPRECATION")
private fun validate(context: Context, apk: File, pkg: String) {
	val pm = context.packageManager
	// Some versions read the signers of an archive only for GET_SIGNATURES.
	val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
	val archive = pm.archiveInfo(apk, flags) ?: throw IOException("Invalid APK")
	if (archive.packageName != pkg) throw IOException("Wrong package: ${archive.packageName}")
	val installed = try {
		pm.installedInfo(pkg, flags)
	} catch (_: PackageManager.NameNotFoundException) {
		null
	}
	if (installed != null && archive.longVersionCode < installed.longVersionCode) {
		throw IOException("Older version: ${archive.versionName}")
	}
	val si = archive.signingInfo
	val certs = si?.apkContentsSigners.orEmpty().toSet() + si?.signingCertificateHistory.orEmpty() +
		archive.signatures.orEmpty()
	// May be empty on API < 33: the installer verifies the signature of an update anyway, but not of a new app.
	if (certs.isEmpty() && installed != null) return
	val signers = (installed ?: pm.installedInfo(context.packageName, flags)).signingInfo?.apkContentsSigners.orEmpty()
	if (signers.isEmpty() || signers.any { it !in certs }) throw IOException("Signature mismatch")
}

/**
 * Does nothing if already downloaded, so a retry after a failed launch does not download again.
 * [onProgress] is called on the IO thread. The APK is deleted on failure or cancellation.
 */
suspend fun downloadApk(
	context: Context,
	release: ReleaseInfo,
	onProgress: (downloaded: Long, total: Long) -> Unit
): Result<File> = withContext(Dispatchers.IO) {
	val dir = updateDir(context)
	val part = File(dir, "$APK.part")
	val apk = File(dir, APK)
	// Different builds may have the same size.
	val cached = apk.length() == release.sizeBytes && context.packageManager.archiveInfo(apk, 0)?.let {
		it.packageName == release.packageName && !isUpdate(release.version, it.versionName.orEmpty())
	} == true
	// Validated again: the app may have been uninstalled since, and the check of a new app is stricter.
	if (cached && runCatching { validate(context, apk, release.packageName) }.isSuccess) {
		return@withContext Result.success(apk)
	}
	try {
		dir.mkdirs()
		open(release.downloadUrl).fetch {
			val total = contentLengthLong.takeIf { it > 0 } ?: release.sizeBytes
			inputStream.use { inp ->
				part.outputStream().use { out ->
					val buf = ByteArray(64 * 1024)
					var done = 0L
					while (true) {
						ensureActive()
						val n = inp.read(buf)
						if (n < 0) break
						out.write(buf, 0, n)
						done += n
						onProgress(done, total)
					}
				}
			}
		}
		if (!part.renameTo(apk)) throw IOException("Failed to rename $part")
		validate(context, apk, release.packageName)
		Result.success(apk)
	} catch (e: Exception) {
		dir.deleteRecursively()
		if (e is CancellationException) throw e
		Result.failure(e)
	}
}

/** Deletes the update directory unless it holds a complete APK that is an update. */
fun cleanupStaleUpdate(context: Context) {
	val dir = updateDir(context)
	val archive = File(dir, APK).takeIf(File::isFile)?.let { context.packageManager.archiveInfo(it, 0) }
	val version = archive?.versionName
	val installed = archive?.let { installedVersion(context, it.packageName) }
	if (version == null || installed == null || !isUpdate(version, installed)) dir.deleteRecursively()
}
