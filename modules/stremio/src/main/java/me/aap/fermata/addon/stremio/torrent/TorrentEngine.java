package me.aap.fermata.addon.stremio.torrent;

import static me.aap.utils.async.Completed.completed;

import org.libtorrent4j.AlertListener;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.PieceFinishedAlert;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import me.aap.utils.app.App;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.async.Promise;
import me.aap.utils.log.Log;

/**
 * Embedded BitTorrent engine (libtorrent via libtorrent4j) for streaming Stremio torrent
 * streams. One torrent is active at a time; data lives in the app cache and is deleted when
 * another torrent is opened or the engine restarts.
 */
public final class TorrentEngine implements AlertListener {
	private static final int METADATA_TIMEOUT_SEC = 120;
	private static final long READAHEAD_BYTES = 32L * 1024 * 1024;
	private static final String[] DEFAULT_TRACKERS = {
			"udp://tracker.opentrackr.org:1337/announce",
			"udp://open.demonii.com:1337/announce",
			"udp://open.stealth.si:80/announce",
			"udp://exodus.desync.com:6969/announce",
			"udp://tracker.torrent.eu.org:451/announce",
	};
	private static TorrentEngine instance;
	private final SessionManager session = new SessionManager(false);
	private final File dir;
	private final Map<String, Job> jobs = new ConcurrentHashMap<>();
	private final ExecutorService exec = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "Stremio-Torrent");
		t.setDaemon(true);
		return t;
	});

	private TorrentEngine() {
		dir = new File(App.get().getCacheDir(), "stremio-torrents");
		deleteContents(dir);
		//noinspection ResultOfMethodCallIgnored
		dir.mkdirs();
		session.addListener(this);
		SettingsPack sp = new SettingsPack().connectionsLimit(200).activeDownloads(2);
		session.start(new SessionParams(sp));
	}

	public static synchronized TorrentEngine get() {
		if (instance == null) instance = new TorrentEngine();
		return instance;
	}

	/** Opens (or reuses) the torrent; closes any other active torrent first. */
	public synchronized FutureSupplier<Job> open(String infoHash, List<String> trackers) {
		Job j = jobs.get(infoHash);
		if ((j != null) && !j.ready.isFailed()) return j.ready;

		for (Job o : jobs.values()) o.close();
		jobs.clear();

		Job job = new Job(infoHash);
		jobs.put(infoHash, job);
		exec.execute(() -> job.start(trackers));
		return job.ready;
	}

	@Override
	public int[] types() {
		return new int[]{AlertType.PIECE_FINISHED.swig()};
	}

	@Override
	public void alert(Alert<?> alert) {
		if (!(alert instanceof PieceFinishedAlert)) return;
		PieceFinishedAlert a = (PieceFinishedAlert) alert;
		Job j = jobs.get(a.handle().infoHash().toHex());
		if (j != null) j.pieceFinished(a.pieceIndex());
	}

	private static final class PendingRead {
		final Promise<ByteBuffer> promise;
		final Runnable read;

		PendingRead(Promise<ByteBuffer> promise, Runnable read) {
			this.promise = promise;
			this.read = read;
		}
	}

	private static void deleteContents(File d) {
		File[] files = d.listFiles();
		if (files == null) return;
		for (File f : files) {
			if (f.isDirectory()) deleteContents(f);
			//noinspection ResultOfMethodCallIgnored
			f.delete();
		}
	}

	public final class Job {
		final String infoHash;
		final Promise<Job> ready = new Promise<>();
		private final Map<Integer, List<PendingRead>> waiters = new HashMap<>();
		private final Map<Integer, FileChannel> channels = new HashMap<>();
		private final Set<Integer> selected = new HashSet<>();
		private volatile TorrentInfo info;
		private volatile TorrentHandle handle;
		private volatile boolean closed;
		private int pieceLen;
		private int readahead;
		private int lastPrioritized = -1;

		Job(String infoHash) {
			this.infoHash = infoHash;
		}

		void start(List<String> trackers) {
			try {
				StringBuilder m = new StringBuilder("magnet:?xt=urn:btih:").append(infoHash);
				for (String t : trackers) m.append("&tr=").append(URLEncoder.encode(t, "UTF-8"));
				for (String t : DEFAULT_TRACKERS) m.append("&tr=").append(URLEncoder.encode(t, "UTF-8"));

				byte[] data = session.fetchMagnet(m.toString(), METADATA_TIMEOUT_SEC, dir);
				if (data == null) throw new IOException("No peers found for this torrent");
				if (closed) throw new IOException("Torrent closed");

				TorrentInfo ti = TorrentInfo.bdecode(data);
				Priority[] prio = Priority.array(Priority.IGNORE, ti.numFiles());
				session.download(ti, dir, null, prio, null, TorrentFlags.SEQUENTIAL_DOWNLOAD);

				TorrentHandle h = null;
				for (int i = 0; (i < 100) && ((h = session.find(ti.infoHash())) == null); i++) {
					Thread.sleep(100);
				}
				if (h == null) throw new IOException("Failed to start torrent");

				info = ti;
				handle = h;
				pieceLen = ti.pieceLength();
				readahead = (int) Math.max(4, Math.min(64, READAHEAD_BYTES / Math.max(1, pieceLen)));
				ready.complete(this);
			} catch (Throwable ex) {
				Log.e(ex, "Failed to open torrent ", infoHash);
				jobs.remove(infoHash, this);
				ready.completeExceptionally(ex);
			}
		}

		/** Stremio's fileIdx, or the largest file when the add-on didn't specify one. */
		int resolveFile(int fileIdx) {
			FileStorage fs = info.files();
			if ((fileIdx >= 0) && (fileIdx < fs.numFiles())) return fileIdx;
			int best = 0;
			for (int i = 1; i < fs.numFiles(); i++) if (fs.fileSize(i) > fs.fileSize(best)) best = i;
			return best;
		}

		long fileSize(int idx) {
			return info.files().fileSize(idx);
		}

		FutureSupplier<ByteBuffer> read(int idx, long pos, ByteBuffer dst) {
			FileStorage fs = info.files();
			long size = fs.fileSize(idx);
			selectFile(idx, fs, size);

			if (pos >= size) {
				dst.limit(dst.position());
				return completed(dst);
			}

			long abs = fs.fileOffset(idx) + pos;
			int piece = (int) (abs / pieceLen);
			prioritize(piece);
			Promise<ByteBuffer> p = new Promise<>();
			Runnable r = () -> {
				try {
					p.complete(readNow(idx, pos, abs, piece, size, dst));
				} catch (Throwable ex) {
					p.completeExceptionally(ex);
				}
			};

			synchronized (this) {
				if (closed) {
					p.completeExceptionally(new IOException("Torrent closed"));
					return p;
				}
				if (!handle.havePiece(piece)) {
					waiters.computeIfAbsent(piece, k -> new ArrayList<>()).add(new PendingRead(p, r));
					return p;
				}
			}

			r.run();
			return p;
		}

		/** Bytes from pos up to the end of the current (downloaded) piece. */
		private ByteBuffer readNow(int idx, long pos, long abs, int piece, long size, ByteBuffer dst)
				throws IOException {
			long pieceEnd = (long) (piece + 1) * pieceLen;
			int n = (int) Math.min(Math.min(size - pos, pieceEnd - abs), dst.remaining());
			int start = dst.position();
			dst.limit(start + n);
			FileChannel ch = channel(idx);

			while (dst.hasRemaining()) {
				int read = ch.read(dst, pos + (dst.position() - start));
				if (read < 0) break;
			}

			dst.flip();
			dst.position(start);
			return dst;
		}

		private synchronized FileChannel channel(int idx) throws IOException {
			FileChannel ch = channels.get(idx);
			if (ch != null) return ch;
			File f = new File(info.files().filePath(idx, dir.getAbsolutePath()));
			ch = new RandomAccessFile(f, "r").getChannel();
			channels.put(idx, ch);
			return ch;
		}

		/**
		 * Downloads the selected file only. The first and last pieces get top priority because
		 * players read the container index (MP4 moov / MKV cues) before playing.
		 */
		private synchronized void selectFile(int idx, FileStorage fs, long size) {
			if (!selected.add(idx)) return;
			handle.filePriority(idx, Priority.DEFAULT);
			if (size <= 0) return;
			int first = (int) (fs.fileOffset(idx) / pieceLen);
			int last = (int) ((fs.fileOffset(idx) + size - 1) / pieceLen);
			for (int i = 0; (i < 2) && (first + i <= last); i++) handle.setPieceDeadline(first + i, 0);
			for (int i = 0; (i < 2) && (last - i >= first); i++) handle.setPieceDeadline(last - i, 100);
		}

		/** Deadlines just ahead of the read position; a seek drops the old window. */
		private synchronized void prioritize(int piece) {
			if (piece == lastPrioritized) return;
			if ((lastPrioritized < 0) || (piece < lastPrioritized)
					|| (piece > lastPrioritized + readahead)) {
				handle.clearPieceDeadlines();
			}
			lastPrioritized = piece;
			int max = info.numPieces();
			for (int i = 0; (i < readahead) && (piece + i < max); i++) {
				if (!handle.havePiece(piece + i)) handle.setPieceDeadline(piece + i, i * 150);
			}
		}

		void pieceFinished(int piece) {
			List<PendingRead> list;
			synchronized (this) {
				list = waiters.remove(piece);
			}
			if (list != null) for (PendingRead r : list) exec.execute(r.read);
		}

		void close() {
			List<PendingRead> pending = new ArrayList<>();
			synchronized (this) {
				if (closed) return;
				closed = true;
				for (List<PendingRead> l : waiters.values()) pending.addAll(l);
				waiters.clear();
				for (FileChannel ch : channels.values()) {
					try {
						ch.close();
					} catch (IOException ignore) {
					}
				}
				channels.clear();
			}
			for (PendingRead r : pending) r.promise.completeExceptionally(new IOException("Torrent closed"));
			TorrentHandle h = handle;
			if (h != null) session.remove(h, SessionHandle.DELETE_FILES);
		}
	}
}
