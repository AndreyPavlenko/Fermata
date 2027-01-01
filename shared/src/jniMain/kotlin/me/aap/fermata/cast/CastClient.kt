package me.aap.fermata.cast

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.aap.fermata.cast.CastClient.Companion.NS_CONNECTION
import me.aap.fermata.cast.CastClient.Companion.NS_MEDIA
import me.aap.fermata.cast.CastClient.Companion.NS_RECEIVER
import me.aap.fermata.cast.CastClient.Companion.RECEIVER
import me.aap.fermata.core.util.Log
import me.aap.fermata.player.CastDevice

/** Cast V2 channel to one device; [onMessage] gets every non-heartbeat message, [onClose] the disconnect. */
internal class CastClient(
	host: String,
	port: Int,
	private val onMessage: (namespace: String, JsonObject) -> Unit,
	private val onClose: () -> Unit
) : Closeable {
	private val socket: SSLSocket
	private val out: DataOutputStream
	private val requestId = AtomicInteger()
	private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
	private val heartbeat =
		Executors.newSingleThreadScheduledExecutor {
			Thread(it, "Cast heartbeat").apply {
				isDaemon =
					true
			}
		}

	private val closed = AtomicBoolean()
	val localAddress: InetAddress get() = socket.localAddress

	init {
		// Devices use self-signed certificates; Cast senders do not verify them without device auth.
		val trustAll =
			object : X509TrustManager {
				override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

				override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit

				override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
			}
		val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), null) }
		socket = ctx.socketFactory.createSocket() as SSLSocket
		try {
			socket.connect(InetSocketAddress(host, port), 5_000)
			socket.startHandshake()
			// Our PINGs every 5 s get PONGs, so silence this long means the receiver is gone.
			socket.soTimeout = 15_000
			out = DataOutputStream(socket.getOutputStream().buffered())
			send(RECEIVER, NS_CONNECTION, buildJsonObject { put("type", "CONNECT") })
		} catch (e: Exception) {
			val _ = runCatching { socket.close() }
			throw e
		}
		thread(isDaemon = true, name = "Cast reader") { read() }
		heartbeat.scheduleWithFixedDelay(
			{ runCatching { send(RECEIVER, NS_HEARTBEAT, PING) }.onFailure { close() } },
			5,
			5,
			TimeUnit.SECONDS
		)
	}

	private fun read() {
		try {
			val input = DataInputStream(socket.getInputStream().buffered())
			while (!closed.get()) {
				val size = input.readInt()
				if (size !in 0..MAX_FRAME) error("Invalid frame length $size")
				val msg = CastMessage.decode(ByteArray(size).also(input::readFully))
				// Binary payloads decode as empty: skip them and malformed JSON instead of dropping the session.
				val json = runCatching { Json.parseToJsonElement(msg.payload).jsonObject }.getOrNull() ?: continue
				val type = json["type"]?.jsonPrimitive?.content
				when {
					msg.namespace == NS_HEARTBEAT && type == "PING" -> {
						send(msg.source, NS_HEARTBEAT, PONG)
					}

					msg.namespace == NS_CONNECTION && type == "CLOSE" && msg.source == RECEIVER -> {
						break
					}

					else -> {
						json["requestId"]?.jsonPrimitive?.intOrNull?.let { pending.remove(it)?.complete(json) }
						onMessage(msg.namespace, json)
					}
				}
			}
		} catch (e: Exception) {
			if (!closed.get()) Log.w(e) { "Cast connection lost" }
		}
		close()
	}

	@Synchronized
	fun send(dest: String, namespace: String, payload: JsonObject) {
		val bytes = CastMessage(SENDER, dest, namespace, payload.toString()).encode()
		out.writeInt(bytes.size)
		out.write(bytes)
		out.flush()
	}

	/** Sends [payload] with a fresh requestId and awaits the reply carrying it for [timeoutMs]. */
	suspend fun request(dest: String, namespace: String, payload: JsonObject, timeoutMs: Long = 15_000): JsonObject {
		val id = requestId.incrementAndGet()
		val reply = CompletableDeferred<JsonObject>().also { pending[id] = it }
		try {
			send(dest, namespace, JsonObject(payload + ("requestId" to JsonPrimitive(id))))
			return withTimeout(timeoutMs) { reply.await() }
		} finally {
			pending.remove(id)
		}
	}

	override fun close() {
		if (!closed.compareAndSet(false, true)) return
		heartbeat.shutdownNow()
		val _ = runCatching { send(RECEIVER, NS_CONNECTION, buildJsonObject { put("type", "CLOSE") }) }
		val _ = runCatching { socket.close() }
		pending.values.forEach { it.cancel() }
		onClose()
	}

	companion object {
		const val SENDER = "sender-0"
		const val RECEIVER = "receiver-0"
		const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
		const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
		const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
		const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
		private const val MAX_FRAME = 64 * 1024
		private val PING = buildJsonObject { put("type", "PING") }
		private val PONG = buildJsonObject { put("type", "PONG") }
	}
}

/** [CastTransport] to the Default Media Receiver running on a device by [client], sharing files by [server]. */
internal class ClientTransport private constructor(
	private val client: CastClient,
	private val server: CastHttpServer,
	private val transportId: String,
	private val appSession: String,
	override val volume: Float?
) : CastTransport {
	override val baseUrl get() = server.baseUrl

	override fun share(file: File, type: String) = server.share(file, type)

	override fun unshareAll() = server.unshareAll()

	override suspend fun request(payload: JsonObject, timeoutMs: Long): JsonObject? = try {
		client.request(transportId, NS_MEDIA, payload, timeoutMs)
	} catch (e: Exception) {
		// A timeout or the closed channel, not the caller's cancellation.
		currentCoroutineContext().ensureActive()
		Log.w(e) { "Cast request failed" }
		null
	}

	override fun send(payload: JsonObject) {
		runCatching { client.send(transportId, NS_MEDIA, payload) }.onFailure { Log.w(it) { "Cast send failed" } }
	}

	override fun setVolume(level: Float) {
		runCatching {
			client.send(
				RECEIVER,
				NS_RECEIVER,
				buildJsonObject {
					put("type", "SET_VOLUME")
					putJsonObject("volume") { put("level", level) }
					put("requestId", 0)
				}
			)
		}.onFailure { Log.w(it) { "Cast volume failed" } }
	}

	override fun close() {
		val _ =
			runCatching {
				client.send(
					RECEIVER,
					NS_RECEIVER,
					buildJsonObject {
						put("type", "STOP")
						put("sessionId", appSession)
						put("requestId", 0)
					}
				)
			}
		client.close()
		server.close()
	}

	companion object {
		private const val APP_ID = "CC1AD845" // Default Media Receiver

		/** Launches the receiver app on [device] and connects to it; [root] is served to it. */
		suspend fun connect(device: CastDevice, root: File, listener: CastTransport.Listener): ClientTransport {
			var connected: ClientTransport? = null
			try {
				return withContext(Dispatchers.IO) {
					val c = CastClient(device.host, device.port, listener::onMessage, listener::onClose)
					try {
						val reply =
							c.request(
								RECEIVER,
								NS_RECEIVER,
								buildJsonObject {
									put("type", "LAUNCH")
									put("appId", APP_ID)
								}
							)
						val status = reply["status"]?.jsonObject
						val app =
							(status?.get("applications") as? JsonArray)
								?.map { it.jsonObject }
								?.firstOrNull { it["appId"]?.jsonPrimitive?.contentOrNull == APP_ID }
								?: error("Default Media Receiver did not start")
						val transport = app["transportId"]?.jsonPrimitive?.contentOrNull ?: error("No receiver transport")
						c.send(transport, NS_CONNECTION, buildJsonObject { put("type", "CONNECT") })
						val volume = status["volume"]?.jsonObject?.get("level")?.jsonPrimitive?.floatOrNull
						val server = CastHttpServer(c.localAddress, root, InetAddress.getByName(device.host))
						ClientTransport(c, server, transport, app["sessionId"]?.jsonPrimitive?.contentOrNull.orEmpty(), volume)
							.also { connected = it }
					} catch (e: Throwable) {
						c.close()
						throw e
					}
				}
			} catch (e: CancellationException) {
				// Cancelled once connected: withContext drops the result.
				connected?.close()
				throw e
			}
		}
	}
}
