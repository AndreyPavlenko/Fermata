package me.aap.fermata

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import me.aap.fermata.core.secrets.VaultKey
import me.aap.fermata.core.util.Log
import okio.Path

/** The OS credential store. */
internal interface Keyring {
	/** Null if absent; throws if there is no keyring or on a keyring error. */
	operator fun get(name: String): ByteArray?

	/** False if there is no keyring; throws on a keyring error. */
	operator fun set(name: String, value: ByteArray): Boolean
}

/** [VaultKey] in the OS keyring, or in the owner-only [keyFile] if the keyring is unavailable. */
internal class DesktopVaultKey(private val keyFile: Path, private val keyring: Keyring = NativeKeyring) : VaultKey {
	override fun get(): SecretKey? {
		val f = keyFile.toNioPath()
		if (!Files.exists(f)) return key(keyring[NAME] ?: return null)
		// E.g. restored from a backup: tightened, not rejected, so the vault stays readable.
		runCatching { Files.getFileAttributeView(f, PosixFileAttributeView::class.java)?.setPermissions(OWNER_ONLY) }
			.onFailure { Log.w(it) { "Failed to restrict the vault key file permissions: $f" } }
		return key(Files.readAllBytes(f))
	}

	override fun create(): SecretKey {
		val bytes = ByteArray(LEN).also(SecureRandom()::nextBytes)
		val f = keyFile.toNioPath()
		val stored =
			try {
				keyring.set(NAME, bytes)
			} catch (err: Exception) {
				Log.w(err) { "Failed to store the vault key in the OS keyring" }
				false
			}
		if (stored) {
			Files.deleteIfExists(f)
		} else {
			Log.w { "OS keyring unavailable, storing the vault key in $keyFile" }
			f.parent?.let(Files::createDirectories)
			// Written aside and moved: a crash must not leave a truncated key.
			val tmp = f.resolveSibling("${f.fileName}.tmp")
			Files.deleteIfExists(tmp)
			try {
				Files.createFile(tmp, PosixFilePermissions.asFileAttribute(OWNER_ONLY))
			} catch (_: UnsupportedOperationException) {
				Files.createFile(tmp)
			}
			FileChannel.open(tmp, StandardOpenOption.WRITE).use {
				it.write(ByteBuffer.wrap(bytes))
				it.force(true)
			}
			Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		}
		return key(bytes)
	}

	private fun key(bytes: ByteArray): SecretKey {
		check(bytes.size == LEN) { "Invalid vault key size: ${bytes.size}" }
		return SecretKeySpec(bytes, "AES").also { bytes.fill(0) }
	}

	private companion object {
		// Windows generic credential targets are global: namespaced.
		const val NAME = "me.aap.fermata/vault"
		const val LEN = 32
		val OWNER_ONLY: Set<PosixFilePermission> = PosixFilePermissions.fromString("rw-------")
	}
}

private object NativeKeyring : Keyring {
	// No native library on macOS and unsupported architectures: no keyring.
	private val loaded = runCatching { System.loadLibrary("Fermata") }.isSuccess

	override fun get(name: String) = if (loaded) read(name) else throw IOException("No OS keyring")

	override fun set(name: String, value: ByteArray) = loaded && write(name, value)

	private external fun read(name: String): ByteArray?

	private external fun write(name: String, value: ByteArray): Boolean
}
