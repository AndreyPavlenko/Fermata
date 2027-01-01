package me.aap.fermata.core.fs

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import me.aap.fermata.core.prefs.appPrefs
import me.aap.fermata.core.secrets.adopt
import me.aap.fermata.core.secrets.secrets

/** The saved servers of the remote [Vfs]s. */
object VfsServers {
	private const val KEY = "vfs.servers"

	/** The plaintext secrets of an older version could not be moved to [secrets], so they are kept in the prefs. */
	private var legacy = false
	private val _servers =
		MutableStateFlow(
			(appPrefs.get(KEY) { Json.decodeFromString<List<VfsServer>>(it) } ?: emptyList()).let { l ->
				var migrate = false
				l
					.map { s ->
						val ids = ids(s.uri)
						listOf(s.password, s.key, s.passphrase).forEachIndexed { i, v ->
							if (v.isNotEmpty()) migrate = true
							if (!secrets.adopt(ids[i], v)) legacy = true
						}
						s.copy(password = secrets[ids[0]] ?: "", key = secrets[ids[1]] ?: "", passphrase = secrets[ids[2]] ?: "")
					}.also { if (migrate && !legacy) persist(it) }
			}
		)
	val servers = _servers.asStateFlow()
	private var initialized = false

	/** Pushes the saved credentials to the file systems. */
	fun init() {
		if (initialized) return
		initialized = true
		_servers.value.forEach { Vfs.of(it.uri).setCredentials(it.uri, it) }
	}

	fun save(server: VfsServer) {
		val s = server.copy(uri = norm(server.uri))
		val l = _servers.value
		val i = l.indexOfFirst { it.uri == s.uri }
		ids(s.uri).zip(listOf(s.password, s.key, s.passphrase)).forEach { (id, v) -> secrets[id] = v }
		set(if (i < 0) l + s else l.toMutableList().apply { set(i, s) })
		Vfs.of(s.uri).setCredentials(s.uri, s)
	}

	fun remove(uri: String) {
		val u = norm(uri)
		ids(u).forEach { secrets[it] = null }
		set(_servers.value.filter { it.uri != u })
		Vfs.of(u).setCredentials(u, null)
	}

	/** `scheme://host[:port]` is case-insensitive. */
	private fun norm(uri: String) = uri.trimEnd('/').lowercase()

	private fun ids(uri: String) = listOf("vfs.password/$uri", "vfs.key/$uri", "vfs.passphrase/$uri")

	private fun set(l: List<VfsServer>) {
		_servers.value = l
		persist(l)
	}

	private fun persist(l: List<VfsServer>) = appPrefs.set(
		KEY,
		if (legacy) {
			l
		} else {
			l.map {
				it.copy(password = "", key = "", passphrase = "")
			}
		}
	) { Json.encodeToString(it) }
}
