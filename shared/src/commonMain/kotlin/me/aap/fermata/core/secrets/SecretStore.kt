package me.aap.fermata.core.secrets

import me.aap.fermata.core.platform.getPlatform

/**
 * The app secrets: passwords, tokens, keys; never stored in the plain prefs.
 * Ids are namespaced: `ai.gemini.key`, `github.token/<owner>/<name>`, `vfs.password/<uri>`, `tv.xtream.pass/<uid>`.
 * The first access may block on the OS key storage, e.g. a keyring unlock prompt; later reads are from memory. Thread-safe.
 */
interface SecretStore {
	/** Null if absent. */
	operator fun get(id: String): String?

	/**
	 * Removes [id] if [value] is null or empty. If the storage is unavailable, keeps it in memory for this session only.
	 * @return true if the store is persisted, i.e. not only in memory.
	 */
	operator fun set(id: String, value: String?): Boolean
}

/** Moves the plaintext [value] of an older version to [id] unless it is there; true if nothing is left to keep in plaintext. */
fun SecretStore.adopt(id: String, value: String): Boolean = value.isEmpty() || get(id) != null || set(id, value)

val secrets: SecretStore get() = getPlatform().secrets
