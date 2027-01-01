package me.aap.fermata.cast

import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.aap.fermata.core.util.Log
import me.aap.fermata.media.GstMetadataRetriever
import me.aap.fermata.player.CastDevice
import me.aap.fermata.player.Caster
import me.aap.fermata.player.PlaybackSource
import me.aap.fermata.player.Player

/**
 * [Caster] creating [RemotePlayer]s; [root] holds their HLS sessions and is wiped on start, [source] opens the media
 * the receiver cannot read by its URI (SAF).
 */
class CastController(private val root: File, private val source: (String) -> PlaybackSource? = { null }) : Caster {
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + logErrors)
	private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
	override val devices: StateFlow<List<CastDevice>> = _devices.asStateFlow()
	private val _target = MutableStateFlow<CastDevice?>(null)
	override val target: StateFlow<CastDevice?> = _target.asStateFlow()
	private val retriever = GstMetadataRetriever(source)

	// Outlives a discovery: a button moved in the layout restarts it and must not lose the devices.
	private val seen = ConcurrentHashMap<String, Pair<CastDevice, Long>>()
	private var discoverers = 0
	private var discovery: Job? = null
	private var players = 0
	private val cleanup = scope.launch { root.deleteRecursively() }

	@Synchronized
	override fun discover(enabled: Boolean) {
		discoverers = (discoverers + if (enabled) 1 else -1).coerceAtLeast(0)
		if (discoverers > 0 && discovery == null) {
			discovery = scope.launch { discoverLoop() }
		} else if (discoverers == 0) {
			discovery?.cancel()
			discovery = null
		}
	}

	private suspend fun discoverLoop() = withContext(Dispatchers.IO) {
		val query = Mdns.query()
		val buf = ByteArray(9000)
		while (isActive) {
			try {
				DatagramSocket().use { socket ->
					socket.soTimeout = 500
					var queried = 0L
					while (isActive) {
						val now = System.currentTimeMillis()
						if (now - queried > 3_000) {
							queried = now
							runCatching { socket.send(DatagramPacket(query, query.size, Mdns.GROUP, Mdns.PORT)) }
								.onFailure { Log.d { "mDNS query failed: $it" } }
							seen.values.removeAll { now - it.second > 15_000 }
						} else {
							val packet = DatagramPacket(buf, buf.size)
							try {
								socket.receive(packet)
							} catch (_: SocketTimeoutException) {
								continue
							} catch (e: IOException) {
								Log.d { "mDNS receive failed: $e" }
								delay(1_000.milliseconds)
								continue
							}
							Mdns.parse(buf, packet.length, packet.address)?.let { seen[it.id] = it to now }
						}
						_devices.value = seen.values.map { it.first }.sortedBy { it.name }
					}
				}
			} catch (e: IOException) {
				Log.w(e) { "mDNS socket failed" }
				delay(3_000.milliseconds)
			}
		}
	}

	override fun cast(device: CastDevice?) {
		if (device != null) Log.i { "Casting to ${device.name}" }
		_target.value = device
	}

	// Each player has its own sessions dir: a replaced one may still write to its own.
	override fun createPlayer(device: CastDevice): Player {
		val dir = File(root, "${synchronized(this) { ++players }}")
		return RemotePlayer(
			{ listener ->
				cleanup.join()
				ClientTransport.connect(device, dir, listener)
			},
			NativeCastProducer(),
			dir,
			source,
			retriever::probe,
			onClosed = { _target.compareAndSet(device, null) }
		)
	}
}
