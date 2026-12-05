package me.aap.fermata.addon.stremio.torrent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.util.List;

import me.aap.utils.async.FutureSupplier;
import me.aap.utils.io.AsyncInputStream;
import me.aap.utils.net.ByteBufferSupplier;
import me.aap.utils.resource.Rid;
import me.aap.utils.vfs.VirtualFile;
import me.aap.utils.vfs.VirtualFileSystem;

import static me.aap.utils.async.Completed.completed;
import static me.aap.utils.async.Completed.failed;

/**
 * One file inside a torrent. Reads wait for the needed pieces, which the engine downloads
 * sequentially with deadlines just ahead of the read position.
 */
public final class TorrentFile implements VirtualFile {
	private final Rid rid;
	final String infoHash;
	final int fileIdx;
	@Nullable
	private final String name;
	final List<String> trackers;

	TorrentFile(Rid rid, String infoHash, int fileIdx, @Nullable String name, List<String> trackers) {
		this.rid = rid;
		this.infoHash = infoHash;
		this.fileIdx = fileIdx;
		this.name = name;
		this.trackers = trackers;
	}

	@NonNull
	@Override
	public VirtualFileSystem getVirtualFileSystem() {
		return TorrentFileSystem.getInstance();
	}

	@NonNull
	@Override
	public String getName() {
		return (name != null) ? name : infoHash;
	}

	@NonNull
	@Override
	public Rid getRid() {
		return rid;
	}

	private FutureSupplier<TorrentEngine.Job> job() {
		return TorrentEngine.get().open(infoHash, trackers);
	}

	@Override
	public FutureSupplier<? extends Info> getInfo() {
		return job().map(j -> {
			long len = j.fileSize(j.resolveFile(fileIdx));
			return (Info) () -> len;
		});
	}

	@Override
	public FutureSupplier<Long> getLength() {
		return job().map(j -> j.fileSize(j.resolveFile(fileIdx)));
	}

	@Override
	public AsyncInputStream getInputStream(long offset) {
		return new Stream(offset);
	}

	@Override
	public boolean equals(Object o) {
		return (o instanceof TorrentFile) && rid.equals(((TorrentFile) o).rid);
	}

	@Override
	public int hashCode() {
		return rid.hashCode();
	}

	private final class Stream implements AsyncInputStream {
		private long pos;
		private volatile boolean closed;

		Stream(long pos) {
			this.pos = pos;
		}

		@Override
		public FutureSupplier<ByteBuffer> read(ByteBufferSupplier dst) {
			if (closed) return failed(new java.io.IOException("Stream closed"));
			return job().then(j -> j.read(j.resolveFile(fileIdx), pos, dst.getByteBuffer())).map(b -> {
				pos += b.remaining();
				return b;
			});
		}

		@Override
		public FutureSupplier<Long> skip(long n) {
			pos += n;
			return completed(n);
		}

		@Override
		public void close() {
			closed = true;
		}
	}
}
