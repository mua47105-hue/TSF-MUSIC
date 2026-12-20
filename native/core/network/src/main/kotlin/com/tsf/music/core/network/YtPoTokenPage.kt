package com.tsf.music.core.network

/**
 * A33 — Android WebView BotGuard minter page (port of `PAGE_ENGINE` and
 * `PAGE_HTML` in `src/api/ytPoToken.tsx`).
 *
 * The page runs inside the hidden 1×1 WebView on the youtube.com base URL.
 * It fetches the homepage challenge pair (ytcfg + ytAtN), loads the
 * interpreter script, snapshots the BotGuard VM, calls WAA GenerateIT on
 * jnn-pa.googleapis.com and mints the session webPo and per-video pots.
 * Messages are delivered to Kotlin through `ReactNativeWebView.postMessage`
 * and back through `window.__ytOnMsg`.
 */
const val YT_PO_PAGE_ENGINE: String = """
(function () {
  'use strict';
  var STATE = { ready: false, minting: false, cb: null, token: null, visitorData: '', expiresAt: 0 };

  function send(obj) {
    try { window.ReactNativeWebView.postMessage(JSON.stringify(obj)); } catch (e) { return; }
  }
  function b64url(u8) {
    var s = '';
    for (var i = 0; i < u8.length; i++) s += String.fromCharCode(u8[i]);
    return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  }
  function b64ToU8(b64) {
    var norm = b64.replace(/-/g, '+').replace(/_/g, '/');
    var raw = atob(norm);
    var u8 = new Uint8Array(raw.length);
    for (var i = 0; i < raw.length; i++) u8[i] = raw.charCodeAt(i);
    return u8;
  }
  function bytesOf(str) { return new TextEncoder().encode(str); }

  // balanced-brace object extraction (JS object literal inside the page)
  function extractCallArg(page, marker, requireDirectBrace) {
    var from = 0;
    while (true) {
      var start = page.indexOf(marker, from);
      if (start < 0) return null;
      var openIdx = start + marker.length - 1;
      if (requireDirectBrace) {
        var after = page.slice(openIdx + 1, openIdx + 12).replace(/^\s+/, '');
        if (after.charAt(0) !== '{') { from = start + marker.length; continue; }
      }
      var objStart = page.indexOf('{', openIdx);
      var depth = 0, inStr = false, q = '', esc = false;
      for (var i = objStart; i < page.length; i++) {
        var c = page.charAt(i);
        if (esc) { esc = false; continue; }
        if (c === '\\') { esc = true; continue; }
        if (inStr) { if (c === q) inStr = false; continue; }
        if (c === "'" || c === '"') { inStr = true; q = c; continue; }
        if (c === '{') depth++;
        else if (c === '}') { depth--; if (depth === 0) return page.slice(objStart, i + 1); }
      }
      return null;
    }
  }

  async function loadSession() {
    if (STATE.cb && Date.now() < STATE.expiresAt) return;
    var page = await fetch('https://www.youtube.com/', { credentials: 'include' }).then(function (r) { return r.text(); });
    var ytcfgArg = extractCallArg(page, 'ytcfg.set(', true);
    if (!ytcfgArg) throw new Error('no ytcfg in homepage');
    var cfg = (new Function('return (' + ytcfgArg + ')'))();
    window.yt = { config_: cfg }; // BotGuard reads yt.config_
    STATE.visitorData = (cfg && cfg.INNERTUBE_CONTEXT && cfg.INNERTUBE_CONTEXT.client && cfg.INNERTUBE_CONTEXT.client.visitorData) || '';
    var ytAtArg = extractCallArg(page, 'window.ytAtN({', false);
    if (!ytAtArg) throw new Error('no ytAtN challenge in homepage');
    var attData = (new Function('return (' + ytAtArg + ')'))();
    var attestation = typeof attData.R === 'string' ? JSON.parse(attData.R) : attData.R;
    var bgc = attestation && attestation.bgChallenge;
    if (!bgc || !bgc.program || !bgc.interpreterUrl) throw new Error('ytAtN missing bgChallenge');

    // interpreter via classic script tag (same JS the web player loads)
    var iu = bgc.interpreterUrl.privateDoNotAccessOrElseTrustedResourceUrlWrappedValue;
    await new Promise(function (resolve, reject) {
      var s = document.createElement('script');
      s.src = (iu.indexOf('//') === 0 ? 'https:' : '') + iu;
      s.onload = resolve;
      s.onerror = function () { reject(new Error('interpreter script failed')); };
      document.head.appendChild(s);
    });
    if (!window[bgc.globalName]) throw new Error('vm global missing after script');

    // VM snapshot (port of the BotGuard client invoke protocol)
    var vm = window[bgc.globalName];
    STATE.cb = await new Promise(function (resolve, reject) {
      var settled = false;
      var timeout = setTimeout(function () { if (!settled) { settled = true; reject(new Error('vm setup timeout')); } }, 10000);
      try {
        vm.a(bgc.program, function (asyncSnapshot, shutdown, passEvent, checkCamera) {
          if (settled) return;
          settled = true;
          clearTimeout(timeout);
          resolve(asyncSnapshot);
        }, true, undefined, function () {}, [[], []], undefined, false, [function () {}, function () {}, function () {}, function () {}, function () {}]);
      } catch (e) { settled = true; clearTimeout(timeout); reject(e); }
    });
    STATE.token = null;
    STATE.expiresAt = Date.now() + 11 * 60 * 60 * 1000;
  }

  async function ensureToken() {
    if (STATE.token && Date.now() < STATE.expiresAt) return STATE.token;
    var out = [];
    var resp = await new Promise(function (resolve, reject) {
      var timeout = setTimeout(function () { reject(new Error('snapshot timeout')); }, 10000);
      try {
        STATE.cb(function (r) { clearTimeout(timeout); resolve(r); }, [undefined, undefined, out, undefined]);
      } catch (e) { clearTimeout(timeout); reject(e); }
    });
    var gen = await fetch('https://jnn-pa.googleapis.com/${'$'}rpc/google.internal.waa.v1.Waa/GenerateIT', {
      method: 'POST',
      headers: { 'content-type': 'application/json+protobuf', 'x-goog-api-key': 'AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw', 'x-user-agent': 'grpc-web-javascript/0.1' },
      body: JSON.stringify(['O43z0dpjhgX20SCx4KAo', resp]),
    }).then(function (r) { return r.json(); });
    var token = gen && gen[0];
    if (!token) throw new Error('GenerateIT returned no token');
    var getMinter = out[0];
    if (!getMinter) throw new Error('VM emitted no webPo minter');
    STATE.token = await getMinter(b64ToU8(token));
    if (typeof STATE.token !== 'function') throw new Error('minter not a function');
    return STATE.token;
  }

  async function mint(binding) {
    await loadSession();
    var minter = await ensureToken();
    var pot = b64url(await minter(bytesOf(binding)));
    if (!pot || pot.length < 16) throw new Error('mint produced empty token');
    return pot;
  }

  async function handle(req) {
    try {
      if (req.type === 'yt-mint-session') {
        await loadSession();
        var webPot = await mint(STATE.visitorData);
        send({ type: 'yt-session', reqId: req.reqId, visitorData: STATE.visitorData, webPot: webPot });
        return;
      }
      if (req.type === 'yt-mint-player') {
        var pot = await mint(req.videoId);
        send({ type: 'yt-player-pot', reqId: req.reqId, videoId: req.videoId, pot: pot });
        return;
      }
      send({ type: 'yt-error', reqId: req.reqId, error: 'unknown request type' });
    } catch (e) {
      // a failed session setup poisons the VM state — force full reload next time
      STATE.cb = null; STATE.token = null; STATE.expiresAt = 0;
      send({ type: 'yt-error', reqId: req.reqId, error: String((e && e.message) || e).slice(0, 120) });
    }
  }

  window.__ytOnMsg = function (raw) {
    try { handle(typeof raw === 'string' ? JSON.parse(raw) : raw); } catch (e) { send({ type: 'yt-error', error: String(e).slice(0, 120) }); }
  };
  document.addEventListener('message', function (ev) { window.__ytOnMsg(ev.data); });
  window.addEventListener('message', function (ev) { if (ev.data && ev.data !== '[object Object]') window.__ytOnMsg(ev.data); });
  send({ type: 'yt-page-live' });
})();
"""

val YT_PO_PAGE_HTML: String =
    "<!doctype html><html><head><meta charset=\"utf-8\" /></head><body><script>" +
        YT_PO_PAGE_ENGINE +
        "</script></body></html>"
