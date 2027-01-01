package me.aap.fermata.core.secrets

import java.io.FileOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json
import me.aap.fermata.core.util.Log
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/** The key of a [VaultSecretStore]: AES-256, usable with AES/GCM/NoPadding. */
interface VaultKey {
	/** Null if absent; throws if the key storage is unavailable. */
	fun get(): SecretKey?

	/** Creates and stores a new key replacing any old one; throws if it cannot be stored. */
	fun create(): SecretKey
}

/** [SecretStore] in the AES-GCM encrypted file [path]: a JSON object of id to value. */
class VaultSecretStore(private val path: Path, private val key: VaultKey) : SecretStore {
	@Volatile
	private var map: Map<String, String>? = null
	private var secretKey: SecretKey? = null
	private var unavailable = false
	private var warned = false
	private var dirty = false

	override fun get(id: String): String? = (map ?: synchronized(this) { loaded() })[id]

	override fun set(id: String, value: String?): Boolean = synchronized(this) {
		val old = loaded()
		val new = if (value.isNullOrEmpty()) old - id else old + (id to value)
		if (new == old) return !unavailable && !dirty
		map = new
		if (unavailable) {
			if (!warned) {
				warned = true
				Log.w { "Secret storage unavailable, secrets are kept in memory only" }
			}
			return false
		}
		// load() already called key.get() if the vault exists, so no cached key means no vault to protect.
		val k =
			try {
				secretKey ?: key.create()
			} catch (err: Exception) {
				Log.e(err) { "Failed to create the vault key" }
				unavailable = true
				return false
			}
		secretKey = k
		try {
			write(new, k)
			dirty = false
			true
		} catch (err: Exception) {
			Log.e(err) { "Failed to write the vault $path" }
			dirty = true
			false
		}
	}

	private fun loaded(): Map<String, String> = map ?: load().also { map = it }

	private fun load(): Map<String, String> {
		if (!fs.exists(path)) return emptyMap()
		val k =
			try {
				key.get()
			} catch (err: Exception) {
				Log.e(err) { "Failed to get the vault key" }
				unavailable = true
				return emptyMap()
			}
		if (k == null) {
			Log.w { "The vault key is lost, the vault $path will be replaced on the next write" }
			return emptyMap()
		}
		secretKey = k
		return try {
			val data = fs.read(path) { readByteArray() }
			if (data.isNotEmpty() && data[0] != VERSION) {
				Log.e { "Unsupported vault version ${data[0]}: $path" }
				unavailable = true
				return emptyMap()
			}
			require(data.size > 1 + IV_LEN) { "Invalid vault format" }
			val c = Cipher.getInstance(ALG)
			c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(TAG_BITS, data, 1, IV_LEN))
			val json = c.doFinal(data, 1 + IV_LEN, data.size - 1 - IV_LEN).decodeToString()
			Json.decodeFromString<Map<String, String>>(json)
		} catch (err: Exception) {
			if (err is AEADBadTagException || err is IllegalArgumentException) {
				Log.e(err) { "The vault $path is corrupted, it will be replaced on the next write" }
			} else {
				Log.e(err) { "Failed to read the vault $path" }
				unavailable = true
			}
			emptyMap()
		}
	}

	private fun write(m: Map<String, String>, k: SecretKey) {
		val c = Cipher.getInstance(ALG)
		c.init(Cipher.ENCRYPT_MODE, k)
		val iv = c.iv
		check(iv.size == IV_LEN) { "Unexpected IV size: ${iv.size}" }
		val enc = c.doFinal(Json.encodeToString(m).encodeToByteArray())
		path.parent?.let(fs::createDirectories)
		val tmp = "$path.tmp".toPath()
		FileOutputStream(tmp.toFile()).use {
			it.write(VERSION.toInt())
			it.write(iv)
			it.write(enc)
			it.fd.sync()
		}
		fs.atomicMove(tmp, path)
	}

	private companion object {
		const val ALG = "AES/GCM/NoPadding"
		const val VERSION: Byte = 1
		const val IV_LEN = 12
		const val TAG_BITS = 128
		val fs = FileSystem.SYSTEM
	}
}
