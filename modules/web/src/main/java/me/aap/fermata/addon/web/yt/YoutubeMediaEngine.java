package me.aap.fermata.addon.web.yt;

import static me.aap.fermata.media.pref.MediaPrefs.MEDIA_ENG_YT;
import static me.aap.fermata.util.Utils.dynCtx;
import static me.aap.utils.async.Completed.completed;

import android.content.Context;
import android.content.res.Resources;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.support.v4.media.MediaMetadataCompat;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.res.ResourcesCompat;
import androidx.media.AudioFocusRequestCompat;

import com.google.android.play.core.splitcompat.SplitCompat;

import me.aap.fermata.BuildConfig;
import me.aap.fermata.addon.web.R;
import me.aap.fermata.addon.web.yt.YoutubeAddon.VideoScale;
import me.aap.fermata.media.engine.MediaEngine;
import me.aap.fermata.media.lib.ExtPlayable;
import me.aap.fermata.media.lib.ExtRoot;
import me.aap.fermata.media.lib.MediaLib;
import me.aap.fermata.media.lib.MediaLib.BrowsableItem;
import me.aap.fermata.media.lib.MediaLib.PlayableItem;
import me.aap.fermata.media.service.MediaSessionCallback;
import me.aap.fermata.ui.activity.MainActivityDelegate;
import me.aap.fermata.ui.view.VideoView;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.log.Log;
import me.aap.utils.text.SharedTextBuilder;
import me.aap.utils.ui.UiUtils;
import me.aap.utils.ui.menu.OverlayMenu;
import me.aap.utils.ui.menu.OverlayMenuItem;
import me.aap.utils.vfs.VirtualResource;
import me.aap.utils.vfs.generic.GenericFileSystem;

/**
 * @author Andrey Pavlenko
 */
class YoutubeMediaEngine implements MediaEngine, OverlayMenu.SelectionHandler {
	private static final int VIDEO_QUALITY_MASK = 1 << 31;
	private static final String ID = "youtube";
	private static final String CURRENT_ID = ID + ":current";
	private static final String NEXT_ID = ID + ":next";
	private static final String PREV_ID = ID + ":prev";
	private static final String END_ID = ID + ":end";
	private final YoutubeWebView web;
	private final MediaSessionCallback cb;
	private final ExtRoot mediaRoot;
	private final YoutubeItem next;
	private final YoutubeItem prev;
	private final YoutubeItem end;
	private YoutubeItem current;
	private String qualityUrl;
	private boolean ignorePause;

	public YoutubeMediaEngine(YoutubeWebView web, MainActivityDelegate a) {
		this.web = web;
		cb = a.getMediaSessionCallback();
		mediaRoot = new ExtRoot("youtube", a.getLib());
		next = new YoutubeItem(NEXT_ID, mediaRoot, GenericFileSystem.getInstance().create("http://youtube.com/next"));
		prev = new YoutubeItem(PREV_ID, mediaRoot, GenericFileSystem.getInstance().create("http://youtube.com/prev"));
		end = new YoutubeItem(END_ID, mediaRoot, GenericFileSystem.getInstance().create("http://youtube.com/end")) {
			@NonNull
			@Override
			public FutureSupplier<PlayableItem> getNextPlayable() {
				return completed(next);
			}
		};
	}

	void playing(String url) {
		// A video reopened paused while something else is playing (e.g. music in Fermata): leave that
		// playback alone and only pause the video, which then plays when it's started from the page
		if (web.isReopeningPaused() && cb.isPlaying() && (cb.getEngine() != this)) {
			web.videoPlaying();
			return;
		}

		if (BuildConfig.AUTO && web.getAddon().skipAd()) {
			web.loadUrl("javascript:(function(){" +
					"if(window.__fermataSkipAd) return;" +
					"window.__fermataSkipAd=true;" +
					"var tries=0;" +
					"function restore(v){if(window.__fermataAdFast){try{if(v){v.playbackRate=(window.__fermataAdRate||1);}}catch(e){}window.__fermataAdFast=false;window.__fermataAdRate=undefined;}}" +
					"var t=setInterval(function(){" +
					"var ad=document.querySelector('.ad-showing,.ad-interrupting');" +
					"var v=document.querySelector('video');" +
					"if(!ad){restore(v);if(++tries>20){clearInterval(t);window.__fermataSkipAd=false;}return;}" +
					"tries=0;if(!window.__fermataAdFast){window.__fermataAdRate=(v&&typeof v.playbackRate==='number')?v.playbackRate:1;}window.__fermataAdFast=true;" +
					"var skip=ad.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button,.videoAdUiSkipButton,button[id^=\"skip-button\"]')||document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button,.videoAdUiSkipButton,button[id^=\"skip-button\"]');" +
					"if(skip){try{skip.click();}catch(e){}}" +
					"if(!v) v=ad.querySelector('video');" +
					"if(v&&isFinite(v.duration)&&v.duration>0&&v.currentTime<v.duration-0.5){try{v.playbackRate=16;v.currentTime=Math.max(v.currentTime,v.duration-0.5);}catch(e){}}" +
					"},500);" +
					"setTimeout(function(){restore(document.querySelector('video'));clearInterval(t);window.__fermataSkipAd=false;},60000);" +
					"})();");
		}

		if (url.startsWith("blob:")) url = url.substring(5);
		current = new Current(url);
		if (!web.getAddon().autoHighestQuality()) {
			qualityUrl = null;
		} else if (!url.isEmpty() && !url.equals(qualityUrl)) {
			qualityUrl = url;
			web.setHighestVideoQuality();
		}
		cb.setEngine(this);
		cb.onEngineStarted(this);
		web.videoPlaying();
	}

	void ended() {
		current = end;
		qualityUrl = null;
		cb.onEngineEnded(this);
	}

	YoutubeWebView getWebView() {
		return web;
	}

	void pageRemoved() {
		if (cb.getEngine() == this) cb.onStop();
	}

	void paused() {
		// Only this page's playback: the video may be paused while another engine is playing
		if (cb.getEngine() != this) return;
		ignorePause = true;
		cb.onPause();
		ignorePause = false;
	}

	@Override
	public int getId() {
		return MEDIA_ENG_YT;
	}

	@Override
	public void prepare(PlayableItem source) {
		if (source == next) {
			web.next();
		} else if (source == prev) {
			web.prev();
		} else {
			cb.onEnginePrepared(this);
		}
	}

	@Override
	public void start() {
		web.play();
	}

	@Override
	public void stop() {
		if ((current == null) || (current == end)) return;
		current = null;
		qualityUrl = null;
		web.stop();
	}

	@Override
	public void pause() {
		if (!ignorePause) web.pause();
	}

	@Override
	public PlayableItem getSource() {
		return current;
	}

	@Override
	public FutureSupplier<Long> getDuration() {
		return web.getDuration();
	}

	@Override
	public FutureSupplier<Long> getPosition() {
		return web.getPosition();
	}

	@Override
	public void setPosition(long position) {
		web.setPosition(position);
	}

	@Override
	public FutureSupplier<Float> getSpeed() {
		return web.getSpeed();
	}

	@Override
	public void setSpeed(float speed) {
		web.setSpeed(speed);
	}

	@Override
	public void setVideoView(VideoView view) {
	}

	@Override
	public float getVideoWidth() {
		return 0;
	}

	@Override
	public float getVideoHeight() {
		return 0;
	}

	@Override
	public void close() {
	}

	@Override
	public boolean requestAudioFocus(@Nullable AudioManager audioManager, @Nullable AudioFocusRequestCompat audioFocusReq) {
		return true;
	}

	@Override
	public void releaseAudioFocus(@Nullable AudioManager audioManager, @Nullable AudioFocusRequestCompat audioFocusReq) {
	}

	@Override
	public boolean hasVideoMenu() {
		return true;
	}

	@Override
	public void contributeToMenu(OverlayMenu.Builder b) {
		Context ctx = dynCtx(web.getContext());
		Resources r = ctx.getResources();
		SplitCompat.install(ctx);
		b.addItem(R.id.video_quality,
				ResourcesCompat.getDrawable(r, R.drawable.video_quality, ctx.getTheme()),
				r.getString(R.string.video_quality)).setFutureSubmenu(this::videoQualityMenu);
		b.addItem(me.aap.fermata.R.id.video_scaling,
				ResourcesCompat.getDrawable(r, R.drawable.video_scaling, ctx.getTheme()),
				r.getString(me.aap.fermata.R.string.video_scaling)).setSubmenu(this::videoScalingMenu);
	}

	private FutureSupplier<Void> videoQualityMenu(OverlayMenu.Builder b) {
		b.setSelectionHandler(this);
		return web.getVideoQualities().timeout(1100).main()
				.onFailure(err -> Log.e(err, "Failed to load video qualities"))
				.map(qualities -> {
					if ((qualities == null) || (qualities.isEmpty())) {
						b.addItem(me.aap.fermata.R.id.auto, null, me.aap.fermata.R.string.auto)
								.setChecked(true, true);
						return null;
					}

					String[] all = qualities.split(";");
					for (int i = 0; i < all.length; i++) {
						String q = all[i];
						if (q.startsWith("*")) q = q.substring(1);
						//noinspection StringEquality
						b.addItem(UiUtils.getArrayItemId(i), null, q).setChecked(q != all[i], true)
								.setData(i | VIDEO_QUALITY_MASK);
					}
					return null;
				});
	}

	private void videoScalingMenu(OverlayMenu.Builder b) {
		VideoScale scale = web.getAddon().getScale();
		b.addItem(me.aap.fermata.R.id.video_scaling_best, null, me.aap.fermata.R.string.video_scaling_best)
				.setChecked(scale == VideoScale.CONTAIN, true);
		b.addItem(me.aap.fermata.R.id.video_scaling_fill, null, me.aap.fermata.R.string.video_scaling_fill)
				.setChecked(scale == VideoScale.FILL, true);
		b.addItem(R.id.video_scaling_fill_proportional, null, R.string.video_scaling_fill_proportional)
				.setChecked(scale == VideoScale.COVER, true);
		b.addItem(me.aap.fermata.R.id.video_scaling_orig, null, me.aap.fermata.R.string.video_scaling_orig)
				.setChecked(scale == VideoScale.NONE, true);
		b.setSelectionHandler(this);
	}

	@Override
	public boolean menuItemSelected(OverlayMenuItem item) {
		int itemId = item.getItemId();
		if (itemId == me.aap.fermata.R.id.video_scaling_best) {
			web.setScale(VideoScale.CONTAIN);
			return true;
		} else if (itemId == me.aap.fermata.R.id.video_scaling_fill) {
			web.setScale(VideoScale.FILL);
			return true;
		} else if (itemId == R.id.video_scaling_fill_proportional) {
			web.setScale(VideoScale.COVER);
			return true;
		} else if (itemId == me.aap.fermata.R.id.video_scaling_orig) {
			web.setScale(VideoScale.NONE);
			return true;
		} else if (item.getData() instanceof Integer) {
			int d = item.getData();
			if ((d & VIDEO_QUALITY_MASK) != 0) web.setVideoQuality(d & ~VIDEO_QUALITY_MASK);
		}
		return false;
	}

	@Override
	public boolean isSplitModeSupported() {
		return false;
	}

	static boolean isYoutubeItem(MediaLib.Item i) {
		return (i instanceof YoutubeItem);
	}

	private static class YoutubeItem extends ExtPlayable {
		public YoutubeItem(String id, @NonNull BrowsableItem parent, @NonNull VirtualResource resource) {
			super(id, parent, resource);
		}

		@Override
		public boolean isSeekable() {
			return true;
		}

		@Override
		public boolean isVideo() {
			return true;
		}

		@Override
		public int getVideoEnginePref() {
			return MEDIA_ENG_YT;
		}

		@Override
		public boolean equals(@Nullable Object obj) {
			return obj == this;
		}

		@Override
		protected String buildSubtitle(MediaMetadataCompat md, SharedTextBuilder tb) {
			return null;
		}
	}

	private final class Current extends YoutubeItem {
		private final String watchUrl;

		public Current(String url) {
			super(CURRENT_ID, mediaRoot, GenericFileSystem.getInstance().create(url));
			this.watchUrl = url;
		}

		@NonNull
		@Override
		protected FutureSupplier<MediaMetadataCompat> loadMeta() {
			String vid = YoutubeUrls.videoId(watchUrl);
			if (!isValidVideoId(vid)) vid = YoutubeUrls.videoId(web.getUrl());
			if (!isValidVideoId(vid)) vid = null;
			final String id = vid;
			final String thumbUri = (id == null) ? null : "https://i.ytimg.com/vi/" + id + "/hqdefault.jpg";
			FutureSupplier<String> getTitle = web.getVideoTitle();
			FutureSupplier<android.graphics.Bitmap> getThumb = loadThumb(thumbUri);
			return web.getDuration().then(dur -> getTitle.then(title -> getThumb.map(bmp -> {
				MediaMetadataCompat.Builder b = new MediaMetadataCompat.Builder();
				b.putString(MediaMetadataCompat.METADATA_KEY_TITLE, title);
				b.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
				if (thumbUri != null) b.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, thumbUri);
				if (bmp != null) {
					b.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bmp);
					b.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, bmp);
					b.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, bmp);
				}
				Log.d("YouTube thumb meta: id=", id, " bmp=", (bmp != null), " uri=", thumbUri, " watchUrl=", watchUrl);
				return b.build();
			})));
		}

		private static boolean isValidVideoId(String id) {
			if ((id == null) || (id.length() != 11)) return false;
			for (int i = 0; i < id.length(); i++) {
				char c = id.charAt(i);
				if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-'))
					return false;
			}
			return true;
		}

		private static final java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap> THUMB_CACHE =
				new java.util.concurrent.ConcurrentHashMap<>();

		private static FutureSupplier<android.graphics.Bitmap> loadThumb(String thumbUri) {
			if ((thumbUri == null) || thumbUri.isEmpty()) return completed((android.graphics.Bitmap) null);
			android.graphics.Bitmap cached = THUMB_CACHE.get(thumbUri);
			if (cached != null) return completed(cached);
			me.aap.utils.async.Promise<android.graphics.Bitmap> p = new me.aap.utils.async.Promise<>();
			new Thread(() -> {
				try {
					java.net.URL url = new java.net.URL(thumbUri);
					java.net.HttpURLConnection c = (java.net.HttpURLConnection) url.openConnection();
					c.setConnectTimeout(5000);
					c.setReadTimeout(5000);
					try (java.io.InputStream in = c.getInputStream()) {
						android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeStream(in);
						Log.d("YouTube thumb loaded: ", thumbUri, " bmp=", (bmp != null));
						if (bmp != null) THUMB_CACHE.put(thumbUri, bmp);
						p.complete(bmp);
					} finally {
						c.disconnect();
					}
				} catch (Throwable ex) {
					Log.d(ex, "YouTube thumb load failed: ", thumbUri);
					p.complete(null);
				}
			}, "yt-thumb").start();
			return p;
		}

		@NonNull
		@Override
		public FutureSupplier<PlayableItem> getPrevPlayable() {
			return completed(prev);
		}

		@NonNull
		@Override
		public FutureSupplier<PlayableItem> getNextPlayable() {
			return completed(next);
		}
	}
}
