package me.aap.fermata.auto.install.adb

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import java.net.InetAddress
import java.net.NetworkInterface

const val ADB_CONNECT_SERVICE = "_adb-tls-connect._tcp"
const val ADB_PAIRING_SERVICE = "_adb-tls-pairing._tcp"

/**
 * Discovers the Wireless debugging [serviceType] of this device and reports the port of the most recently resolved
 * one. Services of other devices in the same network are ignored. All callbacks run on the main thread.
 */
@RequiresApi(34)
class AdbMdns(context: Context, private val serviceType: String, private val onPortChanged: (Int?) -> Unit) {
	private val appContext = context.applicationContext
	private val nsd = appContext.getSystemService(NsdManager::class.java)
	private val executor = appContext.mainExecutor
	private val main = Handler(Looper.getMainLooper())
	private val ports = LinkedHashMap<String, Int>()
	private val callbacks = HashMap<String, NsdManager.ServiceInfoCallback>()
	private var port: Int? = null

	// Also identifies the current discovery session, callbacks of a stopped one are ignored.
	private var listener: NsdManager.DiscoveryListener? = null

	@MainThread
	fun start() {
		if (listener != null) return
		// API 37+ opens a blocking system device picker if discoverServices() is called without ACCESS_LOCAL_NETWORK.
		if (Build.VERSION.SDK_INT >= 37 &&
			appContext.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) !=
			PackageManager.PERMISSION_GRANTED
		) {
			Log.w(TAG, "Missing ACCESS_LOCAL_NETWORK; skipping discovery of $serviceType")
			return
		}
		val l = object : NsdManager.DiscoveryListener {
			override fun onServiceFound(info: NsdServiceInfo) {
				main.post { if (listener === this) watch(info) }
			}

			override fun onServiceLost(info: NsdServiceInfo) {
				main.post { if (listener === this) lost(info.serviceName) }
			}

			override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
				Log.w(TAG, "Discovery of $type failed: $errorCode")
				main.post { if (listener === this) listener = null }
			}

			override fun onDiscoveryStarted(type: String) {}
			override fun onDiscoveryStopped(type: String) {}
			override fun onStopDiscoveryFailed(type: String, errorCode: Int) {}
		}
		listener = l
		runCatching { nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure {
			Log.w(TAG, "Discovery of $serviceType failed", it)
			listener = null
		}
	}

	/** Does not report the port change. */
	@MainThread
	fun stop() {
		val l = listener ?: return
		listener = null
		try {
			nsd.stopServiceDiscovery(l)
		} catch (_: Exception) {}
		callbacks.values.forEach {
			try {
				nsd.unregisterServiceInfoCallback(it)
			} catch (_: Exception) {}
		}
		callbacks.clear()
		ports.clear()
		port = null
	}

	private fun lost(name: String) {
		callbacks.remove(name)?.let {
			try {
				nsd.unregisterServiceInfoCallback(it)
			} catch (_: Exception) {}
		}
		update(name, null)
	}

	private fun watch(info: NsdServiceInfo) {
		val name = info.serviceName
		if (name in callbacks) return
		val cb = object : NsdManager.ServiceInfoCallback {
			override fun onServiceUpdated(si: NsdServiceInfo) {
				if (callbacks[name] === this) accept(name, si.hostAddresses, si.port)
			}

			override fun onServiceLost() {
				if (callbacks[name] === this) update(name, null)
			}

			override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
				Log.w(TAG, "Watching $name failed: $errorCode")
				callbacks.remove(name, this)
			}

			override fun onServiceInfoCallbackUnregistered() {}
		}
		callbacks[name] = cb
		runCatching { nsd.registerServiceInfoCallback(info, executor, cb) }.onFailure {
			Log.w(TAG, "Watching $name failed", it)
			callbacks.remove(name)
		}
	}

	private fun accept(name: String, addresses: List<InetAddress>, port: Int) =
		update(name, port.takeIf { it in 1..65535 && isLocal(addresses) })

	private fun update(name: String, newPort: Int?) {
		// Re-insert, so the latest resolved service wins.
		ports.remove(name)
		if (newPort != null) ports[name] = newPort
		val p = ports.values.lastOrNull()
		if (p == port) return
		port = p
		onPortChanged(p)
	}

	private fun isLocal(addresses: List<InetAddress>): Boolean {
		if (addresses.any { it.isLoopbackAddress }) return true
		// Raw bytes: IPv6 scope IDs break InetAddress equality.
		val local = runCatching {
			NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { it.inetAddresses.toList() }
		}.getOrDefault(emptyList())
		return addresses.any { a -> local.any { it.address.contentEquals(a.address) } }
	}

	private companion object {
		const val TAG = "AdbMdns"
	}
}
