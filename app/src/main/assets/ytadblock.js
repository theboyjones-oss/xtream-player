// PanGaze ad blocker for YouTube (runs in YouTube's pages before YouTube's own code, in the Android app).
// 1. Takes the adverts out of the video information YouTube sends the player, so no advert is scheduled.
// 2. If an advert still starts, it's muted, skipped to its end and its Skip button pressed.
// 3. Hides advert boxes on the pages (feed, search, under videos) and YouTube's "ad blockers" pop-up.
(function () {
  if (window.__pgAdBlock) return;
  window.__pgAdBlock = true;
  var AD_KEYS = ['adPlacements', 'adSlots', 'playerAds', 'adBreakHeartbeatParams', 'adBreakParams'];

  function prune(o, depth) {
    if (!o || typeof o !== 'object' || (depth || 0) > 4) return o;
    try {
      for (var i = 0; i < AD_KEYS.length; i++) if (AD_KEYS[i] in o) delete o[AD_KEYS[i]];
      if (o.playerResponse) prune(o.playerResponse, (depth || 0) + 1);
      if (o.response && typeof o.response === 'object') prune(o.response, (depth || 0) + 1);
      if (Array.isArray(o)) for (var j = 0; j < o.length && j < 8; j++) prune(o[j], (depth || 0) + 1);
    } catch (e) {}
    return o;
  }

  // the video information arrives as JSON (when you open a video) ...
  var parse = JSON.parse;
  JSON.parse = function () {
    var r = parse.apply(this, arguments);
    try { if (r && typeof r === 'object' && (r.streamingData || r.playerResponse || r.adPlacements || r.playerAds)) prune(r); } catch (e) {}
    return r;
  };
  var rj = Response.prototype.json;
  Response.prototype.json = function () {
    return rj.apply(this, arguments).then(function (r) {
      try { if (r && typeof r === 'object' && (r.streamingData || r.playerResponse || r.adPlacements || r.playerAds)) prune(r); } catch (e) {}
      return r;
    });
  };
  // ... or built into the page itself (the first video you open)
  ['ytInitialPlayerResponse', 'playerResponse'].forEach(function (name) {
    try {
      var v = window[name];
      Object.defineProperty(window, name, {
        configurable: true,
        get: function () { return v; },
        set: function (x) { v = prune(x); }
      });
    } catch (e) {}
  });

  // advert boxes and the anti-ad-blocker pop-up
  var CSS = [
    'ytd-ad-slot-renderer', 'ytd-in-feed-ad-layout-renderer', 'ytd-banner-promo-renderer', 'ytd-statement-banner-renderer',
    'ytd-promoted-sparkles-web-renderer', 'ytd-promoted-video-renderer', 'ytd-display-ad-renderer', 'ytd-companion-slot-renderer',
    'ytd-action-companion-ad-renderer', 'ytd-player-legacy-desktop-watch-ads-renderer', '#player-ads', '#masthead-ad',
    'ytd-rich-item-renderer:has(> #content > ytd-ad-slot-renderer)', 'ytd-search-pyv-renderer', 'ytd-merch-shelf-renderer',
    'ytm-promoted-sparkles-web-renderer', 'ytm-promoted-video-renderer', 'ytm-companion-ad-renderer', 'ytm-ad-slot-renderer',
    'ad-slot-renderer', 'ytm-rich-item-renderer:has(ad-slot-renderer)', 'ytm-item-section-renderer:has(ytm-promoted-sparkles-web-renderer)',
    '.ytp-ad-overlay-container', '.ytp-ad-overlay-slot', '.ytp-ad-image-overlay', '.ytp-featured-product', '.ytp-suggested-action',
    'ytd-enforcement-message-view-model', 'tp-yt-paper-dialog:has(ytd-enforcement-message-view-model)', 'ytm-enforcement-message-view-model'
  ].join(',') + '{display:none!important}';
  function addCss() {
    if (document.getElementById('pgAdCss')) return;
    var st = document.createElement('style'); st.id = 'pgAdCss'; st.textContent = CSS;
    (document.head || document.documentElement).appendChild(st);
  }

  // an advert that still got through: mute it, jump to its end, press Skip
  var wasMuted = null;
  function skip() {
    try {
      var player = document.querySelector('.html5-video-player, #movie_player');
      var ad = player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'));
      var v = document.querySelector('video');
      if (ad && v) {
        if (wasMuted === null) wasMuted = v.muted;
        v.muted = true;
        if (isFinite(v.duration) && v.duration > 0 && v.currentTime < v.duration - 0.2) v.currentTime = v.duration - 0.1;
        if (v.playbackRate < 16) try { v.playbackRate = 16; } catch (e) {}
        var b = document.querySelector('.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button, .ytp-ad-skip-button-slot button, button[class*="skip-ad"], .ytm-skip-ad-button');
        if (b) b.click();
      } else if (v && wasMuted !== null) {
        v.muted = wasMuted; wasMuted = null;
        if (v.playbackRate === 16) v.playbackRate = 1;
      }
      // the pop-up can pause the video: carry on
      var dlg = document.querySelector('ytd-enforcement-message-view-model, ytm-enforcement-message-view-model');
      if (dlg) {
        var bd = document.querySelector('tp-yt-iron-overlay-backdrop'); if (bd) bd.remove();
        if (v && v.paused) v.play();
      }
    } catch (e) {}
  }

  function start() {
    addCss();
    var queued = false;   // at most one check per frame: YouTube's pages change constantly
    var soon = function () { if (queued) return; queued = true; requestAnimationFrame(function () { queued = false; skip(); }); };
    try { new MutationObserver(soon).observe(document.documentElement, { subtree: true, childList: true, attributes: true, attributeFilter: ['class'] }); } catch (e) {}
    setInterval(skip, 500);
  }
  if (document.documentElement) start(); else document.addEventListener('DOMContentLoaded', start);
})();
