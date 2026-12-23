package me.aap.fermata.addon.stremio;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;

/**
 * Item ids are "scheme:part1:part2:..." where each part is URL-encoded, so parts may safely
 * contain ':' (Stremio video ids such as "tt0903747:1:2" do).
 */
final class Ids {
	private Ids() {
	}

	static String join(String scheme, String... parts) {
		StringBuilder sb = new StringBuilder(scheme);
		for (String p : parts) sb.append(':').append(enc(p));
		return sb.toString();
	}

	/**
	 * @return the decoded parts after the scheme. The id may be prefixed by an export scheme
	 * (favorites/playlists), so parsing starts at the given scheme.
	 */
	static String[] split(String scheme, String id) {
		int start = id.indexOf(scheme + ':');
		if (start < 0) throw new IllegalArgumentException("Invalid id: " + id);
		String[] s = id.substring(start + scheme.length() + 1).split(":", -1);
		for (int i = 0; i < s.length; i++) s[i] = dec(s[i]);
		return s;
	}

	static String enc(String s) {
		try {
			return URLEncoder.encode((s == null) ? "" : s, "UTF-8");
		} catch (UnsupportedEncodingException ex) {
			throw new RuntimeException(ex);
		}
	}

	static String dec(String s) {
		try {
			return URLDecoder.decode(s, "UTF-8");
		} catch (UnsupportedEncodingException ex) {
			throw new RuntimeException(ex);
		}
	}

	/** Encoding for Stremio resource path segments (spaces as %20, not '+'). */
	static String path(String s) {
		return enc(s).replace("+", "%20");
	}
}
