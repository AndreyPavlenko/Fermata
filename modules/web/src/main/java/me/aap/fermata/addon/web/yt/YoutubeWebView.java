package me.aap.fermata.addon.web.yt;

import static me.aap.fermata.addon.web.yt.YoutubeJsInterface.JS_ERR;
import static me.aap.fermata.addon.web.yt.YoutubeJsInterface.JS_EVENT;
import static me.aap.fermata.addon.web.yt.YoutubeJsInterface.JS_FULL_SCREEN;
import static me.aap.fermata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_ENDED;
import static me.aap.fermata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_FOUND;
import static me.aap.fermata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_PAUSED;
import static me.aap.fermata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_PLAYING;
import static me.aap.fermata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_PROGRESS;
import static me.aap.fermata.addon.web.yt.YoutubeJsInterface.JS_VIDEO_QUALITIES;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.SystemClock;
import android.support.v4.media.session.PlaybackStateCompat;
import android.util.AttributeSet;
import android.webkit.CookieManager;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONTokener;

import java.util.List;

import me.aap.fermata.BuildConfig;
import me.aap.fermata.addon.web.FermataChromeClient;
import me.aap.fermata.addon.web.FermataJsInterface;
import me.aap.fermata.addon.web.FermataWebView;
import me.aap.fermata.media.service.MediaSessionCallback;
import me.aap.fermata.ui.activity.MainActivityDelegate;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.async.Promise;
import me.aap.utils.log.Log;
import me.aap.utils.pref.PreferenceStore;

/**
 * @author Andrey Pavlenko
 */
public class YoutubeWebView extends FermataWebView {
	private static final String CLEAR_HIGHEST_VIDEO_QUALITY_JS =
			"function clearFermataQ() {\n" +
					"  if (!window.__fermataQ) return;\n" +
					"  if (window.__fermataQ.timeout) clearTimeout(window.__fermataQ.timeout);\n" +
					"  if (window.__fermataQ.player && window.__fermataQ.handler) {\n" +
					"    try { window.__fermataQ.player.removeEventListener('onStateChange', window.__fermataQ.handler); } catch(e) {}\n" +
					"  }\n" +
					"  window.__fermataQ = null;\n" +
					"}\n";
	private YoutubeJsInterface js;
	// Reported by the page: the bare video, which has no YouTube controls, is what's in full screen
	boolean videoFullScreen;
	// Going back from a page without history loads the home: clear the page left from its history
	private boolean homeAsFirstPage;
	// The video this page is reopening, set as it was once it starts playing
	@Nullable
	private Video reopening;
	// A voice search asked to open the first result when the search results page loads
	private boolean autoOpenFirstVideo;
	// Voice-opened video may need native fullscreen fallback (no user gesture for JS fullscreen)
	private boolean voiceOpenedPendingFullscreen;
	// Voice-opened playback can start muted by autoplay policy; unmute on first real gesture
	private boolean voiceOpenedNeedsUnmute;

	// left: when it stopped playing, as SystemClock.elapsedRealtime(), or now if it's playing
	record Video(String url, long position, boolean playing, long left) {
		Video(String url, long position, boolean playing) {
			this(url, position, playing, SystemClock.elapsedRealtime());
		}
	}

	public YoutubeWebView(Context context) {
		super(context);
	}

	public YoutubeWebView(Context context, AttributeSet attrs) {
		super(context, attrs);
	}

	public YoutubeWebView(Context context, AttributeSet attrs, int defStyle) {
		super(context, attrs, defStyle);
	}

	@Override
	protected FermataJsInterface createJsInterface() {
		MainActivityDelegate a = MainActivityDelegate.get(getContext());
		return js = new YoutubeJsInterface(this, new YoutubeMediaEngine(this, a));
	}

	@Override
	public YoutubeAddon getAddon() {
		return (YoutubeAddon) super.getAddon();
	}

	void setAutoOpenFirstVideo(boolean v) {
		autoOpenFirstVideo = v;
	}

	boolean isVoiceOpenedPendingFullscreen() {
		return voiceOpenedPendingFullscreen;
	}

	void clearVoiceOpenedPendingFullscreen() {
		voiceOpenedPendingFullscreen = false;
	}

	private void openFirstVideoResult() {
		voiceOpenedPendingFullscreen = true;
		voiceOpenedNeedsUnmute = true;
		String js = "(function(){" +
				"var id=String(Date.now())+Math.random();" +
				"window.__fermataAutoOpenId=id;" +
				"window.__fermataAutoOpenCancel=function(){window.__fermataAutoOpenId=null;};" +
				"var tries=0;" +
				"function pick(){" +
				"if(window.__fermataAutoOpenId!==id) return;" +
				"if(!/\\/results(\\?|$|\\/)/.test(location.pathname+location.search)){window.__fermataAutoOpenId=null;return;}" +
				"var a=document.querySelector('ytm-video-with-context-renderer a[href*=\"/watch?v=\"]')" +
				"||document.querySelector('ytm-compact-video-renderer a[href*=\"/watch?v=\"]')" +
				"||document.querySelector('ytm-video-card-renderer a[href*=\"/watch?v=\"]')" +
				"||document.querySelector('a.media-item-thumbnail-container[href*=\"/watch?v=\"]')" +
				"||document.querySelector('a.compact-media-item-image[href*=\"/watch?v=\"]')" +
				"||document.querySelector('a#video-title[href*=\"/watch?v=\"]');" +
				"if(a&&a.href){window.__fermataAutoOpenId=null;a.click();return;}" +
				"if(tries++<40){setTimeout(pick,250);}else{window.__fermataAutoOpenId=null;}" +
				"}" +
				"pick();" +
				"})();";
		Log.d("Voice search: opening first YouTube video result");
		evaluateJavascript(js, null);
	}

	private void cancelAutoOpenFirstVideo() {
		autoOpenFirstVideo = false;
		evaluateJavascript("if(window.__fermataAutoOpenCancel){window.__fermataAutoOpenCancel();}else{window.__fermataAutoOpenId=null;}", null);
	}

	private void injectVoiceUnmuteOnGesture() {
		String js = "(function(){" +
				"if(window.__fermataVoiceUnmute) return;" +
				"window.__fermataVoiceUnmute=true;" +
				"function unmute(){" +
				"var p=document.querySelector('#movie_player')||document.querySelector('.html5-video-player');" +
				"try{if(p&&p.unMute) p.unMute(); if(p&&p.playVideo) p.playVideo();}catch(e){}" +
				"var v=document.querySelector('video');" +
				"try{if(v){v.muted=false; if(v.paused) v.play().catch(function(){});}}catch(e){}" +
				"window.__fermataVoiceUnmute=false;" +
				"document.removeEventListener('touchend',unmute,true);" +
				"document.removeEventListener('click',unmute,true);" +
				"document.removeEventListener('keydown',unmute,true);" +
				"}" +
				"document.addEventListener('touchend',unmute,true);" +
				"document.addEventListener('click',unmute,true);" +
				"document.addEventListener('keydown',unmute,true);" +
				"})();";
		Log.d("Voice search: inject unmute-on-gesture");
		evaluateJavascript(js, null);
	}

	@Override
	public void onPreferenceChanged(PreferenceStore store, List<PreferenceStore.Pref<?>> prefs) {
		super.onPreferenceChanged(store, prefs);

		if (getAddon().autoHighestQualityChanged(prefs)) {
			if (getAddon().autoHighestQuality()) setHighestVideoQuality();
			else clearHighestVideoQuality();
		}

		if (YoutubeSponsorBlock.isPreferenceChanged(prefs)) injectSponsorBlock();
	}

	@Override
	public void loadUrl(@NonNull String url) {
		if ((url.startsWith("http://") || url.startsWith("https://"))
				&& !YoutubeUrls.isSearchResultsUrl(url)) {
			cancelAutoOpenFirstVideo();
		}
		if (YoutubeUrls.isSearchResultsUrl(url)) {
			voiceOpenedPendingFullscreen = false;
		}
		Log.d("Loading URL: " + url);
		super.loadUrl(url);
	}

	// A page opened directly, e.g. a resumed video, has no history to go back to: going back still
	// leads to YouTube's home, as from any page reached from it
	@Override
	public boolean canGoBack() {
		if (super.canGoBack()) return true;
		String url = getUrl();
		return (url != null) && !YoutubeUrls.isHomeUrl(url);
	}

	@Override
	public void goBack() {
		cancelAutoOpenFirstVideo();
		voiceOpenedPendingFullscreen = false;
		voiceOpenedNeedsUnmute = false;
		MediaSessionCallback cb = MainActivityDelegate.get(getContext()).getMediaSessionCallback();
		if (cb.getEngine() instanceof YoutubeMediaEngine) cb.onStop();

		if (super.canGoBack()) {
			super.goBack();
		} else {
			// The home becomes the first page once loaded, as if the page had been reached from it
			homeAsFirstPage = true;
			loadUrl(YoutubeUrls.HOME);
		}
	}

	@Override
	public void onActivityEvent(MainActivityDelegate a, long e) {
		// The page is gone with its activity (e.g. Fermata Auto exited from Android Auto), and nothing
		// can continue its playback. Switching to another section only detaches it until it's shown again.
		if ((e == ACTIVITY_DESTROY) && (js != null)) js.pageRemoved();
		super.onActivityEvent(a, e);
	}

	/**
	 * A car screen has no saved state to restore its page from, as a phone screen does, and a car that's
	 * switched off doesn't always close it. When a new one opens while the previous one's page is still
	 * there with a video, take it over, as "Resume last video" would, within its time limit. The previous
	 * page is stopped either way.
	 */
	@Nullable
	static Video takeOverVideo(MediaSessionCallback cb, YoutubeWebView page) {
		if (!(cb.getEngine() instanceof YoutubeMediaEngine eng) || (eng.getWebView() == page)) return null;
		Video v = eng.getWebView().getVideo(cb);
		if (v == null) return null;
		cb.onStop();
		return page.getAddon().isRecentInCar(v.left()) ? v : null;
	}

	// The video playing or paused on this page
	@Nullable
	private Video getVideo(MediaSessionCallback cb) {
		if (!(cb.getEngine() instanceof YoutubeMediaEngine eng) || (eng.getWebView() != this)) return null;
		String url = getUrl();
		if (!YoutubeUrls.isVideoUrl(url)) return null;
		PlaybackStateCompat st = cb.getPlaybackState();
		int state = st.getState();
		boolean playing = (state == PlaybackStateCompat.STATE_PLAYING);
		if (!playing && (state != PlaybackStateCompat.STATE_PAUSED)) return null;
		long now = SystemClock.elapsedRealtime();
		long pos = st.getPosition();
		if (!playing) return new Video(url, pos, false, st.getLastPositionUpdateTime());
		pos += (long) ((now - st.getLastPositionUpdateTime()) * st.getPlaybackSpeed());
		return new Video(url, pos, true, now);
	}

	/**
	 * Open a video at its position, playing or paused. It's set as it was when it starts playing rather
	 * than after a delay, as the page may take a while to load, e.g. in a car that's just been started.
	 */
	void reopen(Video v) {
		String url = v.url();
		if (YoutubeUrls.isVideoUrl(url)) {
			reopening = v;
			url = YoutubeUrls.withStartTime(url, v.position());
		}
		loadUrl(url);
	}

	// Called when this page's video starts playing
	boolean isReopeningPaused() {
		return (reopening != null) && !reopening.playing();
	}

	void videoPlaying() {
		Video v = reopening;
		reopening = null;
		String pause = (v != null && !v.playing())
				? "try { if ((p != null) && p.pauseVideo) p.pauseVideo(); } catch (e) {}\n" +
				"if ((v != null) && !v.paused) v.pause();\n"
				: "";
		// Pause a reopened-paused video through YouTube's player so its controls stay in sync.
		// Also unmute on every start: voice-open/autoplay can start muted without a user gesture.
		loadUrl("javascript:var v = document.querySelector('video');\n" +
				"var p = document.querySelector('#movie_player') ||\n" +
				"  document.querySelector('.html5-video-player');\n" +
				pause +
				"try { if ((p != null) && p.unMute) p.unMute(); } catch (e) {}\n" +
				"if (v != null) { v.muted = false; }");
	}

	@Override
	protected void urlChanged(String url) {
		if (YoutubeUrls.isVideoUrl(url)) {
			// Another video opened before the reopened one started
			if ((reopening != null) &&
					!YoutubeUrls.videoId(url).equals(YoutubeUrls.videoId(reopening.url()))) reopening = null;
			if (voiceOpenedNeedsUnmute) {
				voiceOpenedNeedsUnmute = false;
				injectVoiceUnmuteOnGesture();
			}
			return;
		}
		// Leaving the video within the page (e.g. YouTube's own back button) leaves it like goBack(),
		// even though YouTube keeps playing it as a muted preview
		MediaSessionCallback cb = MainActivityDelegate.get(getContext()).getMediaSessionCallback();
		if ((cb.getEngine() instanceof YoutubeMediaEngine eng) && (eng.getWebView() == this)) cb.onStop();
	}

	@Override
	protected void pageLoaded(String uri) {
		if (homeAsFirstPage && YoutubeUrls.isHomeUrl(uri)) {
			homeAsFirstPage = false;
			clearHistory();
		}
		attachListeners();
		injectSponsorBlock();
		addFocusHighlight();
		CookieManager.getInstance().flush();
		if (autoOpenFirstVideo && YoutubeUrls.isSearchResultsUrl(uri)) {
			autoOpenFirstVideo = false;
			openFirstVideoResult();
		}
		if (voiceOpenedNeedsUnmute && YoutubeUrls.isVideoUrl(uri)) {
			voiceOpenedNeedsUnmute = false;
			injectVoiceUnmuteOnGesture();
		}
	}

	protected void submitForm() {
		if (!me.aap.fermata.BuildConfig.AUTO) return;
		loadUrl("javascript:\n" +
				"var e = new KeyboardEvent('keydown',\n" +
				"{ code: 'Enter', key: 'Enter', keyCode: 13, view: window, bubbles: true });\n" +
				"document.activeElement.dispatchEvent(e);\n" +
				"e = new KeyboardEvent('keyup',\n" +
				"{ code: 'Enter', key: 'Enter', keyCode: 13, view: window, bubbles: true });\n" +
				"document.activeElement.dispatchEvent(e);");
	}

	private void attachListeners() {
		String debug = BuildConfig.D ? JS_EVENT + "(" + JS_VIDEO_FOUND + ", null);\n" : "";
		String scale = getAddon().getScale().prefName();
		loadUrl("javascript:\n" +
				// Muted autoplay previews in the feeds reuse the player, they are not user playback.
				// The video pages are the same as in isVideoUrl(): keep the two in sync.
				"function isPreview(v) {\n" +
				"  return v.muted && !/^\\/(watch|shorts|live|embed)/.test(location.pathname);\n" +
				"}\n" +
				"function videoEvent(v, e) {\n" +
				"  if (isPreview(v)) {\n" +
				"    if (!v.fermataPlaying) return;\n" +
				"    e = " + JS_VIDEO_PAUSED + ";\n" +
				"  }\n" +
				"  v.fermataPlaying = (e === " + JS_VIDEO_PLAYING + ");\n" +
				"  " + JS_EVENT + "(e, (e === " + JS_VIDEO_ENDED + ") ? fermataVideoUrl() : v.currentSrc);\n" +
				"}\n" +
				"function attachVideoListeners(v) {\n" +
				"  if (v.getAttribute('FermataAttached') === 'true') return;\n" +
				"  v.setAttribute('FermataAttached', 'true');\n" +
				"  v.style.objectFit = '" + scale + "';\n" + debug +
				"  if ((v.currentTime > 0) && !v.paused && !v.ended) videoEvent(v, " + JS_VIDEO_PLAYING + ");\n" +
				"  v.addEventListener('playing', function(e) {\n" +
				"    v.fermataStopped = false;\n" +
				"    videoEvent(v, " + JS_VIDEO_PLAYING + ");\n" +
				"  });\n" +
				// Stopping resets the position: not one to resume from. A muted video on a video page is still
				// playback (only a muted one elsewhere is a feed preview), so its progress is saved too.
				"  v.addEventListener('pause', function(e) {\n" +
				"    if (!isPreview(v) && !v.fermataStopped) " + JS_EVENT + "(" + JS_VIDEO_PROGRESS +
				", Math.floor(v.currentTime) + '|' + fermataVideoUrl());\n" +
				"    videoEvent(v, " + JS_VIDEO_PAUSED + ");\n" +
				"  });\n" +
				"  v.addEventListener('timeupdate', function(e) {\n" +
				"    if (isPreview(v) || v.fermataStopped) return;\n" +
				"    var t = Math.floor(v.currentTime);\n" +
				"    if ((t % 5 != 0) || (t === v.fermataProgress)) return;\n" +
				"    v.fermataProgress = t;\n" +
				"    " + JS_EVENT + "(" + JS_VIDEO_PROGRESS + ", t + '|' + fermataVideoUrl());\n" +
				"  });\n" +
				"  v.addEventListener('ended', function(e) { videoEvent(v, " + JS_VIDEO_ENDED + "); });\n" +
				// A muted preview unmuted in place becomes the user's playback
				"  v.addEventListener('volumechange', function(e) {\n" +
				"    if (!v.paused && !v.fermataPlaying && !isPreview(v)) videoEvent(v, " + JS_VIDEO_PLAYING + ");\n" +
				"  });\n" +
				"}\n" +
				// Search results and the home feed play videos inline, so the page URL is not
				// always the video URL. The player element knows the video id.
				"function fermataVideoUrl() {\n" +
				"  var h = location.href;\n" +
				"  if ((h.indexOf('/watch?') >= 0) || (h.indexOf('/shorts/') >= 0)) return h;\n" +
				"  var p = document.getElementById('movie_player') ||" +
				" document.querySelector('.html5-video-player');\n" +
				"  try {\n" +
				"    var d = p && p.getVideoData && p.getVideoData();\n" +
				"    if (d && d.video_id) return location.origin + '/watch?v=' + d.video_id;\n" +
				"  } catch (e) {}\n" +
				"  try {\n" +
				"    var u = p && p.getVideoUrl && p.getVideoUrl();\n" +
				"    if (u) return u;\n" +
				"  } catch (e) {}\n" +
				"  return '';\n" +
				"}\n" +
				"function findVideo() {\n" +
				"  var video = document.querySelectorAll('video');" +
				"  video.forEach(attachVideoListeners);\n" +
				"   setTimeout(findVideo, 1000);\n" +
				"}\n" +
				"if (!window.__fermataFullScreen) {\n" +
				"  window.__fermataFullScreen = true;\n" +
				"  document.addEventListener('fullscreenchange', function() {\n" +
				"    var e = document.fullscreenElement;\n" +
				"    " + JS_EVENT + "(" + JS_FULL_SCREEN + ", e ? e.tagName : null);\n" +
				"  });\n" +
				"}\n" +
				"findVideo();");
	}

	private void injectSponsorBlock() {
		String script = YoutubeSponsorBlock.getScript(getContext(), getAddon().getPreferenceStore());
		if (!script.isEmpty()) evaluateJavascript(script, result -> configureSponsorBlock());
		else configureSponsorBlock();
	}

	private void configureSponsorBlock() {
		evaluateJavascript("if (window.FermataSponsorBlock) window.FermataSponsorBlock.configure(" +
				YoutubeSponsorBlock.getConfigJson(getAddon().getPreferenceStore()) + ");", null);
	}

	public void enterPseudoFullScreen() {
		Log.d("Voice search: enterPseudoFullScreen");
		evaluateJavascript("(function(){" +
				"if(window.__fermataPseudoFS) return;" +
				"window.__fermataPseudoFS=true;" +
				"var st=document.createElement('style');" +
				"st.id='fermata-pseudo-fs';" +
				"st.textContent='" +
				"ytm-mobile-topbar-renderer,ytm-pivot-bar-renderer{display:none!important;}" +
				"#player-container-id{position:fixed!important;top:0!important;left:0!important;width:100vw!important;height:100vh!important;max-height:none!important;z-index:2147483647!important;background:#000!important;}" +
				"#movie_player,.html5-video-player,.html5-video-container{width:100%!important;height:100%!important;}" +
				"video.html5-main-video,video.video-stream{width:100%!important;height:100%!important;left:0!important;top:0!important;max-width:100%!important;max-height:100%!important;object-fit:contain!important;}" +
				"';" +
				"(document.head||document.documentElement).appendChild(st);" +
				"function fix(){" +
				"  if(!window.__fermataPseudoFS) return;" +
				"  var p=document.querySelector('#player-container-id');" +
				"  var c=document.querySelector('.html5-video-container');" +
				"  var v=document.querySelector('video.html5-main-video,video.video-stream,video');" +
				"  var ih=window.innerHeight;" +
				"  function S(e,k,val){if(e) try{e.style.setProperty(k,val,'important');}catch(x){}}" +
				"  if(p){S(p,'top','0px');S(p,'left','0px');S(p,'width','100vw');S(p,'height',ih+'px');S(p,'max-height',ih+'px');}" +
				"  if(c){S(c,'position','absolute');S(c,'width','100%');S(c,'height',ih+'px');S(c,'left','0px');S(c,'top','0px');S(c,'max-height',ih+'px');S(c,'min-height','0px');S(c,'overflow','hidden');}" +
				"  if(v){S(v,'position','absolute');S(v,'width','100%');S(v,'height',ih+'px');S(v,'left','0px');S(v,'top','0px');S(v,'max-width','100%');S(v,'max-height',ih+'px');S(v,'min-height','0px');S(v,'object-fit','contain');S(v,'transform','none');}" +
				"}" +
				"window.__fermataPseudoFSFix=fix;" +
				"fix();" +
				"window.__fermataPseudoFSInterval=setInterval(fix,500);" +
				"console.log('Fermata pseudo FS applied');" +
				"})();", null);
	}

	public void exitPseudoFullScreen() {
		Log.d("Voice search: exitPseudoFullScreen");
		evaluateJavascript("(function(){" +
				"window.__fermataPseudoFS=false;" +
				"if(window.__fermataPseudoFSInterval){clearInterval(window.__fermataPseudoFSInterval);window.__fermataPseudoFSInterval=null;}" +
				"var st=document.getElementById('fermata-pseudo-fs');" +
				"if(st&&st.parentNode) st.parentNode.removeChild(st);" +
				"})();", null);
	}

	@Override
	public void onNativeFullScreenExit() {
		exitPseudoFullScreen();
	}

	protected boolean requestFullScreen() {
		// With YouTube's controls, its own button lets YouTube switch to its full screen layout. Without the
		// button (e.g. Shorts) the player goes full screen, and without the player the bare video, as without
		// the option. A refused request falls back to the next one. Only the click can't tell, so whether
		// full screen started is checked after a while.
		loadUrl("javascript:(function() {\n" +
				"  var v = document.querySelector('video');\n" +
				"  if (!v) return;\n" +
				"  var p = " + getAddon().youtubePlayerControls() + " && v.closest('#player-container-id');\n" +
				"  var b = p && p.querySelector('button.fullscreen-icon');\n" +
				"  function fs(e) {\n" +
				"    if ('requestFullscreen' in e) return e.requestFullscreen();\n" +
				"    if ('webkitRequestFullscreen' in e) return Promise.resolve(e.webkitRequestFullscreen());\n" +
				"    return Promise.reject('Method requestFullscreen not found in ' + e);\n" +
				"  }\n" +
				"  function video() {\n" +
				"    fs(v).catch(function(err) { " + JS_EVENT + "(" + JS_ERR + ", '' + err); });\n" +
				"  }\n" +
				"  function player() { fs(p).catch(video); }\n" +
				"  if (!p) video();\n" +
				"  else if (!b) player();\n" +
				"  else {\n" +
				"    b.click();\n" +
				"    setTimeout(function() { if (!document.fullscreenElement) player(); }, 1500);\n" +
				"  }\n" +
				"})();");
		return true;
	}


	void play() {
		loadUrl("javascript:var v = document.querySelector('video'); if (v != null) v.play();");
	}

	void pause() {
		loadUrl("javascript:var v = document.querySelector('video'); if (v != null) v.pause();");
	}

	void stop() {
		// Not a position to save for "Resume last video": the listeners skip the progress of this reset
		loadUrl("javascript:var v = document.querySelector('video');\n" +
				"if (v != null) { v.fermataStopped = true; v.currentTime = 0; v.pause(); }");
	}

	void prev() {
		prevNext(false);
	}

	void next() {
		prevNext(true);
	}

	private void prevNext(boolean next) {
		evaluateJavascript(String.format(java.util.Locale.ROOT, """
				(function() {
				  const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
				  const fn = '%s';
				  if (!p || (typeof p[fn] !== 'function')) return false;
				  p[fn]();
				  return true;
				})();
				""", next ? "nextVideo" : "previousVideo"), r -> {
			if ("true".equals(r)) return;
			// Player API not available, fall back to the page's prev/next buttons
			FermataChromeClient chrome = getWebChromeClient();
			if (chrome == null) return;
			chrome.exitFullScreen().thenRun(() -> evaluateJavascript(String.format(java.util.Locale.ROOT, """
					setTimeout(() => {
					  const buttons = document.querySelectorAll('button.player-middle-controls-prev-next-button');
					  if (buttons.length > %1$d) buttons[%1$d].click();
					}, 600);
					""", next ? 1 : 0), null));
		});
	}

	FutureSupplier<Long> getDuration() {
		return getMilliseconds("duration");
	}

	FutureSupplier<Long> getPosition() {
		return getMilliseconds("currentTime");
	}

	FutureSupplier<String> getVideoQualities() {
		Promise<String> p = js.getResultPromise();
		loadUrl("javascript:\n" +
				"function retryGetVideoQualities(attempt, openMenu) {\n" +
				"  if (attempt < 10) setTimeout(getVideoQualities, 100, attempt + 1, openMenu);\n" +
				"  else " + JS_EVENT + '(' + JS_VIDEO_QUALITIES + ", null);\n" +
				"  return null;\n" +
				"}\n" +
				"function getVideoQualities(attempt, openMenu) {\n" +
				"  if (openMenu) {\n" +
				"    var b = document.querySelector('.player-settings-icon');\n" +
				"    if (b == null) return retryGetVideoQualities(attempt, true);\n" +
				"    b.click();\n" +
				"  }\n" +
				"  var settings = document.querySelector('.player-quality-settings');\n" +
				"  if (settings == null) return retryGetVideoQualities(attempt, false);\n" +
				"  var select = settings.querySelector('.select');\n" +
				"  if (select == null) return retryGetVideoQualities(attempt, false);\n" +
				"  var options = select.querySelectorAll('.option');\n" +
				"  var result = '';\n" +
				"  for (let i = 0; i < options.length; i++) {\n" +
				"    if (i != 0) result += ';';\n" +
				"    if (i == select.selectedIndex) result += '*';\n" +
				"    result += options[i].innerText;\n" +
				"  }\n" +
				"  " + JS_EVENT + '(' + JS_VIDEO_QUALITIES + ", result);\n" +
				"  setTimeout(()=> {settings.parentNode.parentNode.querySelector('" +
				".c3-material-button-button').click();}, 100);\n" +
				"  return result;\n" +
				"}\n" +
				"getVideoQualities(0, true);");
		return p;
	}

	void setVideoQuality(int idx) {
		loadUrl("javascript:\n" +
				"function retrySetVideoQuality(idx, attempt, openMenu) {\n" +
				"  if (attempt < 10) setTimeout(setVideoQuality, 100, idx, attempt + 1, openMenu);\n" +
				"  return false;\n" +
				"}\n" +
				"function setVideoQuality(idx, attempt, openMenu) {\n" +
				"  if (openMenu) {\n" +
				"    var b = document.querySelector('.player-settings-icon');\n" +
				"    if (b == null) return retrySetVideoQuality(idx, attempt, true);\n" +
				"    b.click();\n" +
				"  }\n" +
				"  var settings = document.querySelector('.player-quality-settings');\n" +
				"  if (settings == null) return retrySetVideoQuality(idx, attempt, false);\n" +
				"  var select = settings.querySelector('.select');\n" +
				"  if (select == null) return retrySetVideoQuality(idx, attempt, false);\n" +
				"  var options = select.querySelectorAll('.option');\n" +
				"  var evt = document.createEvent(\"HTMLEvents\");\n" +
				"  evt.initEvent(\"change\", true, true);\n" +
				"  select.selectedIndex = idx;\n" +
				"  options[idx].selected = true;\n" +
				"  select.dispatchEvent(evt);\n" +
				"  setTimeout(()=> {settings.parentNode.parentNode.querySelector('" +
				".c3-material-button-button').click();}, 100);\n" +
				"  return true;\n" +
				"}\n" +
				"setVideoQuality(" + idx + ", 0, true);");
	}

	void setHighestVideoQuality() {
		loadUrl("javascript:\n" +
				"(function() {\n" +
				CLEAR_HIGHEST_VIDEO_QUALITY_JS +
				"  clearFermataQ();\n" +
				"  var state = window.__fermataQ = { player: null, handler: null, timeout: null, attempts: 0 };\n" +
				"  function getPlayer() {\n" +
				"    return document.querySelector('#movie_player') || document.querySelector('.html5-video-player');\n" +
				"  }\n" +
				"  function applyHighest(p) {\n" +
				"    if (!p || typeof p.getAvailableQualityLevels !== 'function') return false;\n" +
				"    var levels = p.getAvailableQualityLevels();\n" +
				"    if (!levels || levels.length === 0) return false;\n" +
				"    var best = null;\n" +
				"    for (var i = 0; i < levels.length; i++) {\n" +
				"      if (levels[i] !== 'auto') { best = levels[i]; break; }\n" +
				"    }\n" +
				"    if (!best) return false;\n" +
				"    if (p.getPlaybackQuality && p.getPlaybackQuality() === best) return true;\n" +
				"    if (typeof p.setPlaybackQualityRange === 'function') p.setPlaybackQualityRange(best, best);\n" +
				"    else if (typeof p.setPlaybackQuality === 'function') p.setPlaybackQuality(best);\n" +
				"    else return false;\n" +
				"    return true;\n" +
				"  }\n" +
				"  function install() {\n" +
				"    var p = getPlayer();\n" +
				"    if (!p || typeof p.addEventListener !== 'function') {\n" +
				"      if (++state.attempts < 50) state.timeout = setTimeout(install, 200);\n" +
				"      return;\n" +
				"    }\n" +
				"    state.player = p;\n" +
				"    state.handler = function(s) {\n" +
				"      if ((s === 1) || (s === 3)) applyHighest(getPlayer() || p);\n" +
				"    };\n" +
				"    p.addEventListener('onStateChange', state.handler);\n" +
				"    applyHighest(p);\n" +
				"  }\n" +
				"  install();\n" +
				"})();");
	}

	void clearHighestVideoQuality() {
		loadUrl("javascript:\n" +
				"(function() {\n" +
				CLEAR_HIGHEST_VIDEO_QUALITY_JS +
				"  clearFermataQ();\n" +
				"})();");
	}

	private FutureSupplier<Long> getMilliseconds(String value) {
		Promise<Long> p = new Promise<>();
		evaluateJavascript(
				"(function(){var v = document.querySelector('video'); return (v != null) ? v." + value +
						" : 0})();",
				v -> {
					try {
						p.complete((long) (Double.parseDouble(v) * 1000));
					} catch (NumberFormatException ex) {
						Log.d(ex);
						p.complete(0L);
					}
				});
		return p;
	}

	void setPosition(long position) {
		double pos = position / 1000d;
		// Seek through YouTube's player API when available: setting currentTime on the media
		// element directly may be ignored or reverted by the player.
		evaluateJavascript(String.format(java.util.Locale.ROOT, """
				(function() {
				  const s = %s;
				  const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
				  if (p && (typeof p.seekTo === 'function')) { p.seekTo(s, true); return; }
				  const v = document.querySelector('video');
				  if (v != null) v.currentTime = s;
				})();
				""", Double.toString(pos)), null);
	}

	FutureSupplier<Float> getSpeed() {
		Promise<Float> p = new Promise<>();
		evaluateJavascript(
				"(function(){var v = document.querySelector('video'); return (v != null) ? v" +
						".playbackRate" +
						" " +
						": 0})();",
				v -> {
					try {
						p.complete(Float.parseFloat(v));
					} catch (NumberFormatException ex) {
						Log.d(ex);
						p.complete(1f);
					}
				});
		return p;
	}

	void setSpeed(float speed) {
		loadUrl("javascript:var v = document.querySelector('video'); if (v != null) v.playbackRate =" +
				" " +
				speed + ";");
	}

	FutureSupplier<String> getVideoTitle() {
		Promise<String> p = new Promise<>();
		// The page title is updated only some time after a video is opened, the player knows it already
		evaluateJavascript("""
				(function() {
				  var v = document.querySelector('video');
				  var p = v && v.closest('#movie_player');
				  var d = p && p.getVideoData && p.getVideoData();
				  return (d && d.title) || document.title;
				})()""", json -> {
			// evaluateJavascript() returns its result as JSON, so a string comes quoted and escaped
			try {
				Object v = new JSONTokener(json).nextValue();
				p.complete((v instanceof String) ? (String) v : null);
			} catch (JSONException ex) {
				p.complete(json);
			}
		});
		return p;
	}

	void setScale(YoutubeAddon.VideoScale scale) {
		getAddon().setScale(scale);
		String p = scale.prefName();
		loadUrl("javascript:" +
				"document.querySelectorAll('video')" +
				".forEach(v=> v.style.objectFit = '" + p + "');");
	}
}
