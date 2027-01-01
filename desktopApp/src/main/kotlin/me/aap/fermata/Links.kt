package me.aap.fermata

import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import me.aap.fermata.core.util.Log

/** Hands [link] over to the running app listening on [socket]; false if there is none. */
internal fun sendLink(socket: Path, link: String) = runCatching {
	SocketChannel.open(UnixDomainSocketAddress.of(socket)).use {
		Channels.newOutputStream(it).write(link.encodeToByteArray())
	}
}.isSuccess

/** Passes the links of [sendLink] to [onLink], on a background thread, unless another running app already does. */
internal fun receiveLinks(socket: Path, onLink: (String) -> Unit) {
	// shortcut: of two apps started at the same moment, the last one gets the links; use a file lock if it matters.
	if (sendLink(socket, "")) return
	val server =
		runCatching {
			// Left by the previous run.
			Files.deleteIfExists(socket)
			ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
		}.getOrElse {
			Log.e(it) { "Links of other instances are unavailable" }
			return
		}
	thread(isDaemon = true, name = "links") {
		while (true) {
			val link =
				server.accept().use { c ->
					runCatching { Channels.newInputStream(c).readAllBytes().decodeToString() }.getOrDefault("")
				}
			if (link.isNotEmpty()) onLink(link)
		}
	}
}
