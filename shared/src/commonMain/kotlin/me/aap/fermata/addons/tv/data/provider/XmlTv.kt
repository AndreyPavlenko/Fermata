package me.aap.fermata.addons.tv.data.provider

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.aap.fermata.core.platform.getPlatform
import me.aap.fermata.core.util.Log
import okio.Buffer
import okio.BufferedSource
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.GzipSource
import okio.Path
import okio.Path.Companion.toPath
import okio.Source
import okio.buffer
import okio.use

/** XMLTV EPG stored in an SQLite database. */
class XmlTv(private val path: Path) {
	// Connections are not thread-safe: each one is confined to its own serial dispatcher.
	private val writer = Dispatchers.IO.limitedParallelism(1)
	private val reader = Dispatchers.IO.limitedParallelism(1)

	// Published only after the schema is created, so the reader may rely on it.
	@Volatile
	private var w: SQLiteConnection? = null
	private var r: SQLiteConnection? = null
	private var closeJob: Job? = null

	@Volatile
	private var closed = false

	private fun open() = BundledSQLiteDriver().open(path.toString()).also { it.execSQL("PRAGMA busy_timeout=5000") }

	/** In WAL mode the reader sees the last committed EPG while an import holds the write transaction. */
	private fun w(): SQLiteConnection {
		check(!closed) { CLOSED }
		return w ?: open().also { c ->
			try {
				check(c.query("PRAGMA journal_mode=WAL") == "wal") { "XMLTV database does not support WAL" }
				listOf(
					"PRAGMA synchronous=NORMAL",
					"CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT)",
					"CREATE TABLE IF NOT EXISTS ch(id TEXT PRIMARY KEY)",
					"CREATE TABLE IF NOT EXISTS name(name TEXT PRIMARY KEY, id TEXT)",
					"CREATE TABLE IF NOT EXISTS prog(ch TEXT, start INTEGER, stop INTEGER, title TEXT, desc TEXT)",
					"CREATE INDEX IF NOT EXISTS prog_ch ON prog(ch, start)"
				).forEach(c::execSQL)
			} catch (e: Throwable) {
				c.close()
				throw e
			}
			w = c
		}
	}

	private suspend fun <T> write(block: (SQLiteConnection) -> T): T = withContext(writer) { block(w()) }

	private suspend fun <T> read(block: (SQLiteConnection) -> T): T {
		// The writer sets up the schema and WAL once, before it may be busy with an import.
		if (w == null) withContext(writer) { w() }
		return withContext(reader) {
			check(!closed) { CLOSED }
			block(r ?: open().also { r = it })
		}
	}

	/** Reloads the EPG if [refresh] is true, [urls] changed or the EPG is older than 12 hours. */
	suspend fun update(urls: Collection<String>, refresh: Boolean) = lockFor(path).withLock {
		val list = urls.distinct()
		val key = list.joinToString("\n")
		val now = now()
		val fs = getPlatform().fileSystem
		val prefix = "${path.name}."
		withContext(Dispatchers.IO) {
			fs
				.list(path.parent!!)
				.filter {
					val name = it.name.removePrefix(prefix)
					it.name.startsWith(prefix) && name.substringBefore('.').toIntOrNull() != null &&
						(name.endsWith(".xml") || name.endsWith(".xml.tmp"))
				}.forEach(fs::delete)
		}
		if (key.isEmpty() ||
			(
				!refresh &&
					write { c ->
						c.query("SELECT v FROM meta WHERE k='urls'") == key &&
							now - (c.query("SELECT v FROM meta WHERE k='time'")?.toLongOrNull() ?: 0) < 43_200_000
					}
				)
		) {
			return@withLock
		}
		val files = ArrayList<Path>(list.size)
		var failed = 0
		try {
			list.forEachIndexed { i, url ->
				val file = "$path.$i.xml".toPath()
				try {
					fetch(url, file)
					files += file
				} catch (e: CancellationException) {
					throw e
				} catch (e: Exception) {
					failed++
					Log.w(e) { "Failed to download XMLTV: $url" }
				}
			}
			// One transaction: readers switch from the old EPG to the complete new one at COMMIT.
			write { c ->
				c.execSQL("BEGIN IMMEDIATE")
				try {
					listOf("ch", "name", "prog").forEach { c.execSQL("DELETE FROM $it") }
					var imported = 0
					files.forEach { f ->
						c.execSQL("SAVEPOINT feed")
						try {
							fs.source(f).buffer().use { src ->
								when {
									src.rangeEquals(0, GZIP) -> GzipSource(src).buffer().use { c.import(it, now) }
									src.rangeEquals(0, XZ) -> xzSource(src).buffer().use { c.import(it, now) }
									else -> c.import(src, now)
								}
							}
							c.execSQL("RELEASE feed")
							imported++
						} catch (e: Exception) {
							try {
								c.execSQL("ROLLBACK TO feed")
								c.execSQL("RELEASE feed")
							} catch (rollback: Exception) {
								e.addSuppressed(rollback)
								throw e
							}
							if (e is CancellationException) throw e
							failed++
							Log.w(e) { "Failed to import XMLTV: $f" }
						}
					}
					check(imported != 0) { "No XMLTV feeds could be imported" }
					// The optional stop is the start of the next program of the channel or, for the last one, an hour later.
					c.execSQL(
						"UPDATE prog SET stop=COALESCE((SELECT MIN(n.start) FROM prog n WHERE n.ch=prog.ch AND " +
							"n.start>prog.start), start+3600000) WHERE stop=0"
					)
					c.execSQL("DELETE FROM meta WHERE k='urls'")
					c.prepare("INSERT OR REPLACE INTO meta VALUES(?, ?)").use { st ->
						if (failed == 0) st.exec("urls", key)
						st.exec("time", now.toString())
					}
					c.execSQL("COMMIT")
				} catch (ex: Throwable) {
					try {
						c.execSQL("ROLLBACK")
					} catch (rollback: Exception) {
						ex.addSuppressed(rollback)
					}
					throw ex
				}
				// The import may grow the WAL by the whole EPG size; reports busy instead of failing if readers block it.
				c.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
			}
		} finally {
			if (files.isNotEmpty()) {
				withContext(NonCancellable + Dispatchers.IO) { files.forEach { fs.delete(it, mustExist = false) } }
			}
		}
	}

	/** Returns the current and following programs of the channel [id] or, if not found, of the first matching name. */
	suspend fun programs(id: String?, names: List<String>, limit: Int, time: Long = now()): List<TvProgram> = read { c ->
		val ch = c.channel(id, names) ?: return@read emptyList()
		c.prepare("SELECT start, stop, title, desc FROM prog WHERE ch=? AND stop>? ORDER BY start LIMIT ?").use { st ->
			st.bindText(1, ch)
			st.bindLong(2, time)
			st.bindLong(3, limit.toLong())
			st.readPrograms()
		}
	}

	suspend fun hasChannel(id: String?, names: List<String>): Boolean = read { it.channel(id, names) != null }

	/** Number of programs of the channel, only those with a title containing [filter] if it's not null. */
	suspend fun programCount(id: String?, names: List<String>, filter: String?): Int = read { c ->
		val ch = c.channel(id, names) ?: return@read 0
		c.prepare("SELECT COUNT(*) FROM prog WHERE ch=? AND (? IS NULL OR title LIKE ? ESCAPE '\\')").use { st ->
			st.bindFilter(ch, filter)
			st.step()
			st.getLong(0).toInt()
		}
	}

	/** Programs ordered by start, see [programCount]. */
	suspend fun programPage(id: String?, names: List<String>, offset: Int, limit: Int, filter: String?): List<TvProgram> =
		read { c ->
			val ch = c.channel(id, names) ?: return@read emptyList()
			c
				.prepare(
					"SELECT start, stop, title, desc FROM prog WHERE ch=? AND (? IS NULL OR title LIKE ? ESCAPE '\\') " +
						"ORDER BY start LIMIT ? OFFSET ?"
				).use { st ->
					st.bindFilter(ch, filter)
					st.bindLong(4, limit.toLong())
					st.bindLong(5, offset.toLong())
					st.readPrograms()
				}
		}

	/** Index of the last program started at or before [time], or 0. See [programCount]. */
	suspend fun programIndexAt(id: String?, names: List<String>, time: Long, filter: String?): Int = read { c ->
		val ch = c.channel(id, names) ?: return@read 0
		val started =
			c
				.prepare("SELECT COUNT(*) FROM prog WHERE ch=? AND (? IS NULL OR title LIKE ? ESCAPE '\\') AND start<=?")
				.use { st ->
					st.bindFilter(ch, filter)
					st.bindLong(4, time)
					st.step()
					st.getLong(0).toInt()
				}
		(started - 1).coerceAtLeast(0)
	}

	/** Idempotent, returns the job closing the database. */
	fun close(): Job {
		closeJob?.let { return it }
		closed = true
		// Queued after a running import, which is aborted by the flag, so the caller (main) is not blocked.
		// The writer is closed last: closing the last connection checkpoints and removes the -wal and -shm files.
		return CoroutineScope(writer)
			.launch {
				withContext(reader) {
					r?.close()
					r = null
				}
				w?.close()
				w = null
			}.also { closeJob = it }
	}

	private fun SQLiteConnection.query(sql: String, arg: String? = null) = prepare(sql).use { st ->
		arg?.let { st.bindText(1, it) }
		if (st.step()) st.getText(0) else null
	}

	private fun SQLiteConnection.channel(id: String?, names: List<String>): String? =
		id?.takeIf { query("SELECT id FROM ch WHERE id=?", it) != null }
			?: names.firstNotNullOfOrNull { query("SELECT id FROM name WHERE name=?", norm(it)) }

	/** Binds the channel to parameter 1 and [filter] LIKE pattern to parameters 2 and 3. */
	private fun SQLiteStatement.bindFilter(ch: String, filter: String?) {
		bindText(1, ch)
		val pattern = filter?.let { "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" }
		(2..3).forEach { i -> if (pattern == null) bindNull(i) else bindText(i, pattern) }
	}

	private fun SQLiteStatement.readPrograms() = buildList {
		while (step()) add(TvProgram(getLong(0), getLong(1), getText(2), if (isNull(3)) null else getText(3)))
	}

	private fun SQLiteConnection.import(src: BufferedSource, now: Long) =
		prepare("INSERT OR IGNORE INTO ch VALUES(?)").use { chSt ->
			prepare("INSERT OR IGNORE INTO name VALUES(?, ?)").use { nameSt ->
				prepare("INSERT INTO prog VALUES(?, ?, ?, ?, ?)").use { progSt ->
					val elements = ArrayList<String>()
					var rootClosed = false
					src.parseXml(
						object : XmlHandler {
							var chId: String? = null
							var start = 0L
							var stop = 0L
							var title: String? = null
							var desc: String? = null
							var text: StringBuilder? = null
							override val wantText get() = text != null

							override fun start(name: String, attrs: Map<String, String>) {
								if (closed) throw CancellationException(CLOSED)
								check(!rootClosed && (elements.isNotEmpty() || name == "tv")) { "Invalid XMLTV root" }
								elements += name
								when (name) {
									"channel" -> {
										chId =
											attrs["id"]?.also {
												chSt.exec(it)
												nameSt.exec(norm(it), it)
											}
									}

									"programme" -> {
										chId = attrs["channel"]
										start = parseTime(attrs["start"])
										stop = parseTime(attrs["stop"])
										title = null
										desc = null
									}

									"display-name", "title", "desc" -> {
										text = StringBuilder()
									}
								}
							}

							override fun end(name: String) {
								check(elements.isNotEmpty() && elements.removeAt(elements.lastIndex) == name) { "Malformed XMLTV" }
								if (name == "tv") rootClosed = true
								val t = text?.trim()?.toString()?.ifEmpty { null }
								text = null
								when (name) {
									"display-name" -> {
										chId?.let { id -> t?.let { nameSt.exec(norm(it), id) } }
									}

									"title" -> {
										if (title == null) title = t
									}

									"desc" -> {
										if (desc == null) desc = t
									}

									"programme" -> {
										val id = chId ?: return
										if (stop != 0L && stop < now - 86_400_000L) return
										progSt.bindText(1, id)
										progSt.bindLong(2, start)
										progSt.bindLong(3, stop)
										progSt.bindText(4, title ?: "")
										desc?.let { progSt.bindText(5, it) } ?: progSt.bindNull(5)
										progSt.step()
										progSt.reset()
									}
								}
							}

							override fun text(t: String) {
								text?.append(t)
							}
						}
					)
					check(rootClosed && elements.isEmpty()) { "Truncated XMLTV" }
				}
			}
		}

	private companion object {
		const val CLOSED = "XMLTV database is closed"
		val GZIP = ByteString.of(0x1f, 0x8b.toByte())
		val XZ = ByteString.of(0xfd.toByte(), 0x37, 0x7a, 0x58, 0x5a, 0x00)
		val locks = HashMap<Path, Mutex>()
		val locksGuard = Mutex()

		suspend fun lockFor(path: Path) = locksGuard.withLock { locks.getOrPut(path) { Mutex() } }

		fun now() = Clock.System.now().toEpochMilliseconds()

		fun norm(s: String) = s.lowercase().filter(Char::isLetterOrDigit)

		fun SQLiteStatement.exec(vararg args: String) {
			args.forEachIndexed { i, a -> bindText(i + 1, a) }
			step()
			reset()
		}

		/** Parses XMLTV time: `yyyyMMddHHmmss +HHMM`. */
		fun parseTime(s: String?): Long {
			if (s == null) return 0

			fun n(i: Int, l: Int) = if (s.length >= i + l) s.substring(i, i + l).toIntOrNull() ?: 0 else 0

			val m = n(4, 2).coerceAtLeast(1)
			val y = n(0, 4) - if (m <= 2) 1 else 0
			val era = (if (y >= 0) y else y - 399) / 400
			val yoe = y - era * 400
			val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + n(6, 2).coerceAtLeast(1) - 1
			val days = era * 146097L + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719468
			var sec = days * 86400 + n(8, 2) * 3600 + n(10, 2) * 60 + n(12, 2)
			val z = s.indexOfAny(charArrayOf('+', '-'), s.indexOfFirst { !it.isDigit() }.coerceAtLeast(0))
			if (z > 0) {
				val off = s.substring(z + 1).trim()
				val min = (off.take(2).toIntOrNull() ?: 0) * 60 + (off.drop(2).take(2).toIntOrNull() ?: 0)
				sec -= if (s[z] == '+') min * 60 else -min * 60
			}
			return sec * 1000
		}
	}
}

internal expect fun xzSource(src: BufferedSource): Source

internal interface XmlHandler {
	val wantText: Boolean

	fun start(name: String, attrs: Map<String, String>)

	fun end(name: String)

	fun text(t: String)
}

private val PI_END = "?>".encodeUtf8()
private val DECL_END = ">".encodeUtf8()
private val COMMENT = "!--".encodeUtf8()
private val COMMENT_END = "-->".encodeUtf8()
private val CDATA = "![CDATA[".encodeUtf8()
private val CDATA_END = "]]>".encodeUtf8()

/** Minimal streaming XML parser. DTD internal subsets are not supported. */
internal fun BufferedSource.parseXml(h: XmlHandler) {
	fun skipPast(end: ByteString): Boolean {
		val i = indexOf(end)
		if (i >= 0) skip(i + end.size)
		return i >= 0
	}

	while (true) {
		val i = indexOf('<'.code.toByte())
		if (i < 0) return
		if (h.wantText && i > 0) h.text(readUtf8(i).unescape()) else skip(i)
		skip(1)
		when {
			exhausted() -> {
				return
			}

			rangeEquals(0, COMMENT) -> {
				if (!skipPast(COMMENT_END)) return
			}

			rangeEquals(0, CDATA) -> {
				skip(CDATA.size.toLong())
				val e = indexOf(CDATA_END)
				if (e < 0) return
				if (h.wantText) h.text(readUtf8(e)) else skip(e)
				skip(CDATA_END.size.toLong())
			}

			else -> {
				when (val c = readByte().toInt()) {
					'?'.code -> {
						if (!skipPast(PI_END)) return
					}

					'!'.code -> {
						if (!skipPast(DECL_END)) return
					}

					'/'.code -> {
						val e = indexOf('>'.code.toByte())
						if (e < 0) return
						h.end(readUtf8(e).trim())
						skip(1)
					}

					else -> {
						val b = Buffer().writeByte(c)
						var q = 0
						while (true) {
							if (exhausted()) return
							val x = readByte().toInt()
							if (q != 0) {
								if (x == q) q = 0
							} else if (x == '"'.code || x == '\''.code) {
								q = x
							} else if (x == '>'.code) {
								break
							}
							b.writeByte(x)
						}
						val t = b.readUtf8()
						val selfClose = t.endsWith('/')
						val s = if (selfClose) t.dropLast(1) else t
						val n = s.length
						var j = (0 until n).firstOrNull { s[it].isWhitespace() } ?: n
						val name = s.substring(0, j)
						val attrs = HashMap<String, String>(4)
						while (true) {
							val eq = s.indexOf('=', j)
							if (eq < 0) break
							var v = eq + 1
							while (v < n && s[v].isWhitespace()) v++
							if (v >= n || (s[v] != '"' && s[v] != '\'')) break
							val e = s.indexOf(s[v], v + 1).let { if (it < 0) n else it }
							attrs[s.substring(j, eq).trim()] = s.substring(v + 1, e).unescape()
							j = e + 1
						}
						h.start(name, attrs)
						if (selfClose) h.end(name)
					}
				}
			}
		}
	}
}

private fun String.unescape(): String {
	if ('&' !in this) return this
	val sb = StringBuilder(length)
	var i = 0
	while (i < length) {
		val e = if (this[i] == '&') indexOf(';', i) else -1
		val cp =
			if (e < 0) {
				null
			} else {
				when (val ent = substring(i + 1, e)) {
					"amp" -> {
						'&'.code
					}

					"lt" -> {
						'<'.code
					}

					"gt" -> {
						'>'.code
					}

					"quot" -> {
						'"'.code
					}

					"apos" -> {
						'\''.code
					}

					else -> {
						if (ent.startsWith("#x") || ent.startsWith("#X")) {
							ent.substring(2).toIntOrNull(16)
						} else if (ent.startsWith('#')) {
							ent.substring(1).toIntOrNull()
						} else {
							null
						}
					}
				}
			}
		if (cp == null) {
			sb.append(this[i++])
			continue
		}
		if (cp < 0x10000) {
			sb.append(cp.toChar())
		} else {
			sb.append((0xD7C0 + (cp shr 10)).toChar()).append((0xDC00 or (cp and 0x3FF)).toChar())
		}
		i = e + 1
	}
	return sb.toString()
}
