package me.aap.fermata.auto.install.adb

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val HOST = "127.0.0.1"
private const val DISCOVERY_TIMEOUT_MS = 10_000L

/** One-shot shell commands through Wireless debugging of this device. */
@RequiresApi(34)
object AdbShell {
	fun isPaired(context: Context): Boolean = AdbKey.isPaired(context)

	fun hasLocalNetworkPermission(context: Context): Boolean = Build.VERSION.SDK_INT < 37 ||
		context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

	fun isWirelessDebugEnabled(context: Context): Boolean = settingEnabled(context, "adb_wifi_enabled")

	fun isDeveloperOptionsEnabled(context: Context): Boolean =
		settingEnabled(context, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)

	private fun settingEnabled(context: Context, key: String): Boolean = try {
		Settings.Global.getInt(context.contentResolver, key, 0) == 1
	} catch (_: SecurityException) {
		false
	}

	suspend fun pair(context: Context, port: Int, code: String): Result<Unit> = withContext(Dispatchers.IO) {
		// Marked inside the blocking block, so a cancelled caller does not lose a completed pairing.
		runCatching {
			AdbPairingClient(HOST, port, code, AdbKey.loadOrCreate(context)).pair()
			AdbKey.setPaired(context, true)
		}
	}

	suspend fun runShell(context: Context, command: String, timeoutMs: Long = 15_000L): Result<String> {
		val port = withContext(Dispatchers.Main) {
			val found = CompletableDeferred<Int>()
			val mdns = AdbMdns(context, ADB_CONNECT_SERVICE) { p -> p?.let(found::complete) }
			try {
				mdns.start()
				withTimeoutOrNull(DISCOVERY_TIMEOUT_MS) { found.await() }
			} finally {
				mdns.stop()
			}
		} ?: return Result.failure(IOException("Wireless debugging service not found"))
		return withContext(Dispatchers.IO) {
			runCatching {
				AdbClient(HOST, port, AdbKey.loadOrCreate(context)).use {
					it.connect()
					it.shell(command, timeoutMs.toInt())
				}
			}.onFailure { if (it is AdbAuthException) AdbKey.setPaired(context, false) }
		}
	}
}
