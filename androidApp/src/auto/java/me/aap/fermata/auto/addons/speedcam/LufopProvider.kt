package me.aap.fermata.auto.addons.speedcam

import android.util.JsonReader
import android.util.JsonToken
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.res.stringResource
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.aap.fermata.R
import me.aap.fermata.addon.AddonContext
import me.aap.fermata.core.model.writeAtomically
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.Log
import me.aap.fermata.ui.component.AlertDialog
import me.aap.fermata.ui.component.LinkPreferenceRow
import okio.Path
import okio.buffer

/** Lufop API, around the location. */
class LufopApi(ctx: AddonContext, private val prefs: SpeedCamPrefs) : AreaCamProvider(CamSource.LufopApi, ctx) {
	override val title get() = R.string.speedcam_source_lufop_api

	/** [SpeedCamPrefs.apiKey] once stable for 1 s: partial keys are never sent. */
	private var key = prefs.apiKey
	override val ready get() = key.isNotEmpty()

	init {
		ctx.launch(Dispatchers.Main) {
			snapshotFlow { prefs.apiKey }.collectLatest {
				if (it == key) return@collectLatest
				delay(1000)
				key = it
				reload()
				if (it.isEmpty()) set(null)
			}
		}
	}

	override suspend fun load(lat: Double, lon: Double, radius: Int) =
		http(String.format(Locale.ROOT, API, URLEncoder.encode(key, "UTF-8"), radius / 1000, lat, lon)) {
			JsonReader(it.bufferedReader()).use(::parse)
		}

	@Composable
	override fun Settings(busy: Boolean, run: (suspend () -> Unit) -> Unit) {
		Field(Icons.Filled.Key, R.string.speedcam_api_key, prefs.apiKey, { prefs.apiKey = it }, true)
		LinkPreferenceRow(Icons.Filled.Refresh, stringResource(R.string.speedcam_reload), enabled = !busy, onClick = ::reload)
	}

	/** `{"s":[column names],"d":[[row values]]}`, columns resolved by name. */
	private fun parse(r: JsonReader): CamDb {
		val b = CamDb.Builder()
		var cols: List<String>? = null
		r.beginObject()
		while (r.hasNext()) {
			when (r.nextName()) {
				"s" -> {
					cols =
						buildList {
							r.beginArray()
							while (r.hasNext()) add(r.nextString())
							r.endArray()
						}
				}

				"d" -> {
					val c = cols ?: throw IOException("Unexpected Lufop response")
					val lat = c.indexOf("lat")
					val lng = c.indexOf("lng")
					val name = c.indexOf("name")
					val azimut = c.indexOf("azimut")
					val limit = c.indexOf("vitesse")
					if (lat < 0 || lng < 0) throw IOException("Unexpected Lufop response")
					val row = arrayOfNulls<String>(c.size)
					r.beginArray()
					while (r.hasNext()) {
						row.fill(null)
						r.beginArray()
						var i = 0
						while (r.hasNext()) {
							val v =
								when (r.peek()) {
									JsonToken.STRING, JsonToken.NUMBER -> {
										r.nextString()
									}

									else -> {
										r.skipValue()
										null
									}
								}
							if (i < row.size) row[i] = v
							i++
						}
						r.endArray()
						// The camera faces the traffic. 0 is either north or unknown: taken as unknown, so it alerts both ways.
						val az =
							row
								.getOrNull(azimut)
								?.toDoubleOrNull()
								?.roundToInt()
								?.mod(360) ?: 0
						b.add(
							row[lat]?.toDoubleOrNull() ?: Double.NaN,
							row[lng]?.toDoubleOrNull() ?: Double.NaN,
							row.getOrNull(name).orEmpty(),
							if (az == 0) -1 else (az + 180) % 360,
							row.getOrNull(limit)?.toIntOrNull() ?: 0
						)
					}
					r.endArray()
				}

				else -> {
					r.skipValue()
				}
			}
		}
		r.endObject()
		if (cols == null) throw IOException("Unexpected Lufop response")
		return b.build(System.currentTimeMillis())
	}

	private companion object {
		const val API = "https://api.lufop.net/api?format=jsonc&nbr=10000&key=%s&m=%d&q=%.5f,%.5f"
	}
}

/** The imported Lufop ASC files: the whole world, so [update] is ignored. */
class LufopFile(ctx: AddonContext) : CamProvider(CamSource.LufopFile, ctx) {
	private val lock = Mutex()
	private val file = getPlatform().configDirPath / "addons" / "speedcam.db"

	override val title get() = R.string.speedcam_source_lufop_file

	override fun enable(on: Boolean) {
		super.enable(on)
		if (!on) return
		job =
			ctx.launch(Dispatchers.Main) {
				lock.withLock {
					set(State.Loading)
					try {
						set(
							withContext(Dispatchers.IO) {
								getPlatform().fileSystem.run { if (exists(file)) read(file) { CamDb.read(this) } else null }
							}
						)
					} catch (e: Exception) {
						if (e is CancellationException) throw e
						Log.e(e) { "Failed to load speed cameras" }
						set(State.Error(e.message ?: e.toString()))
					}
				}
			}
	}

	/** A folder of `*.asc`, one `.asc`, or a zip of them replaces the file db. Throws on failure, keeping the old db. */
	suspend fun import(path: Path): Int = lock.withLock {
		val db =
			withContext(Dispatchers.IO) {
				val fs = getPlatform().fileSystem
				val b = CamDb.Builder()
				val asc = { name: String -> name.endsWith(".asc", true) }
				if (fs.metadata(path).isDirectory) {
					fs.list(path).filter { asc(it.name) }.forEach { p ->
						fs
							.source(p)
							.buffer()
							.inputStream()
							.use(b::addAsc)
					}
				} else {
					fs.source(path).buffer().inputStream().use { i ->
						if (asc(path.name)) {
							b.addAsc(i)
						} else {
							ZipInputStream(i).use { z ->
								generateSequence { z.nextEntry }.filter { !it.isDirectory && asc(it.name) }.forEach { b.addAsc(z) }
							}
						}
					}
				}
				val db = b.build(System.currentTimeMillis())
				if (db.size == 0) throw IOException("No speed cameras found")
				fs.createDirectories(file.parent!!)
				writeAtomically(file, db::write)
				db
			}
		if (enabled) set(db)
		db.size
	}

	/** Deletes the file db. */
	suspend fun clear() = lock.withLock {
		withContext(Dispatchers.IO) { getPlatform().fileSystem.delete(file) }
		if (enabled) set(null)
	}

	@Composable
	override fun Settings(busy: Boolean, run: (suspend () -> Unit) -> Unit) {
		var confirm by remember { mutableStateOf(false) }
		LinkPreferenceRow(
			Icons.Filled.FolderOpen,
			stringResource(R.string.speedcam_import_folder),
			enabled = !busy,
			onClick = getPlatform().folderPicker { p -> if (p != null) run { import(p) } }
		)
		LinkPreferenceRow(
			Icons.Filled.FolderZip,
			stringResource(R.string.speedcam_import_zip),
			enabled = !busy,
			onClick = filePicker(run) { import(it) }
		)
		LinkPreferenceRow(Icons.Filled.DeleteSweep, stringResource(R.string.speedcam_clear), enabled = !busy) {
			confirm = true
		}
		if (confirm) {
			AlertDialog(
				{ confirm = false },
				{
					TextButton({
						confirm = false
						run { clear() }
					}) { Text(stringResource(android.R.string.ok)) }
				},
				{ TextButton({ confirm = false }) { Text(stringResource(android.R.string.cancel)) } },
				text = { Text(stringResource(R.string.speedcam_clear_confirm)) }
			)
		}
	}
}
