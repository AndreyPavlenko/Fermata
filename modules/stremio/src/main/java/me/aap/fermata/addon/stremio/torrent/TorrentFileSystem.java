package me.aap.fermata.addon.stremio.torrent;

import static me.aap.utils.async.Completed.completed;
import static me.aap.utils.async.Completed.failed;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import me.aap.utils.async.FutureSupplier;
import me.aap.utils.pref.PreferenceStore;
import me.aap.utils.resource.Rid;
import me.aap.utils.vfs.VirtualFileSystem;
import me.aap.utils.vfs.VirtualResource;

/**
 * Virtual file system for torrent streams: stremiobt://&lt;infoHash&gt;/&lt;fileIdx&gt;?dn=..&amp;tr=..
 * Mounted in Fermata's VFS manager so its built-in HTTP server can stream these files to the
 * player with range (seek) support.
 */
public final class TorrentFileSystem implements VirtualFileSystem {
	public static final String SCHEME = "stremiobt";
	private static final TorrentFileSystem instance = new TorrentFileSystem();

	private TorrentFileSystem() {
	}

	public static TorrentFileSystem getInstance() {
		return instance;
	}

	public TorrentFile create(String infoHash, int fileIdx, @Nullable String name,
														List<String> trackers) {
		StringBuilder sb = new StringBuilder(SCHEME).append("://").append(infoHash).append('/')
				.append(fileIdx).append("?dn=").append(enc((name == null) ? infoHash : name));
		for (String t : trackers) sb.append("&tr=").append(enc(t));
		return new TorrentFile(Rid.create(sb), infoHash, fileIdx, name, trackers);
	}

	@NonNull
	@Override
	public FutureSupplier<VirtualResource> getResource(Rid rid) {
		try {
			// Parse the raw string: Uri.getQuery() decodes, which would break values containing '&'.
			String s = rid.toString();
			int start = s.indexOf("://") + 3;
			int slash = s.indexOf('/', start);
			int qm = s.indexOf('?', slash);
			String hash = s.substring(start, slash);
			int idx = Integer.parseInt(s.substring(slash + 1, (qm < 0) ? s.length() : qm));
			String name = null;
			List<String> trackers = new ArrayList<>();
			String q = (qm < 0) ? null : s.substring(qm + 1);

			if (q != null) {
				for (String kv : q.split("&")) {
					int i = kv.indexOf('=');
					if (i < 0) continue;
					String k = kv.substring(0, i);
					String v = dec(kv.substring(i + 1));
					if ("dn".equals(k)) name = v;
					else if ("tr".equals(k)) trackers.add(v);
				}
			}

			return completed(new TorrentFile(rid, hash, idx, name, trackers));
		} catch (Exception ex) {
			return failed(ex);
		}
	}

	@NonNull
	@Override
	public Provider getProvider() {
		return TorrentProvider.instance;
	}

	private static String enc(String s) {
		try {
			return URLEncoder.encode(s, "UTF-8");
		} catch (UnsupportedEncodingException ex) {
			throw new RuntimeException(ex);
		}
	}

	private static String dec(String s) {
		try {
			return URLDecoder.decode(s, "UTF-8");
		} catch (UnsupportedEncodingException ex) {
			throw new RuntimeException(ex);
		}
	}

	private static final class TorrentProvider implements Provider {
		static final TorrentProvider instance = new TorrentProvider();
		private static final Set<String> schemes = Collections.singleton(SCHEME);

		@NonNull
		@Override
		public Set<String> getSupportedSchemes() {
			return schemes;
		}

		@NonNull
		@Override
		public FutureSupplier<VirtualFileSystem> createFileSystem(PreferenceStore ps) {
			return completed(TorrentFileSystem.getInstance());
		}
	}
}
