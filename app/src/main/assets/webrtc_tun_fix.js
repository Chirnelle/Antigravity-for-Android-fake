(function() {
  'use strict';
  if (window.__agWebRtcTunFixInstalled) return;
  window.__agWebRtcTunFixInstalled = true;

  window.__agIceIpMap = window.__agIceIpMap || {};
  window.__agUpdateIceIpMap = function(nextMap) {
    for (var key in nextMap) {
      if (Object.prototype.hasOwnProperty.call(nextMap, key)) {
        window.__agIceIpMap[key.toLowerCase()] = nextMap[key];
      }
    }
  };

  var loggedHosts = {};

  var IPV4_RE = /^\d{1,3}(\.\d{1,3}){3}$/;
  function isIpLiteral(host) {
    if (typeof host !== 'string') return false;
    var h = host.trim();
    if (h.charAt(0) === '[' && h.charAt(h.length - 1) === ']') return true;
    if (IPV4_RE.test(h)) return true;
    if (h.indexOf(':') !== -1) return true;
    return false;
  }

  function rewriteIceUrl(rawUrl) {
    if (typeof rawUrl !== 'string') return rawUrl;
    var m = rawUrl.match(/^(stun|turn|turns):(\[[^\]]+\]|[^:/?]+)(.*)$/i);
    if (!m) return rawUrl;
    var scheme = m[1].toLowerCase();
    var host = m[2].toLowerCase();
    var rest = m[3] || '';

    if (scheme === 'turns') return rawUrl;

    if (!window.__agIceIpMap[host]) {
      // Only real hostnames need to be resolved by the native side; IP literals
      // (IPv4 dotted quads, bare or bracketed IPv6) never do.
      if (!isIpLiteral(host) && !loggedHosts[host]) {
        console.info('[AG-WebRTC-HOST] ' + host);
        loggedHosts[host] = true;
      }
      return rawUrl;
    }
    return scheme + ':' + window.__agIceIpMap[host] + rest;
  }

  var TURN_IP_LITERAL_RE = /^turn:(\d{1,3}(?:\.\d{1,3}){3}|\[[^\]]+\])/i;
  var TURNS_HOST_RE = /^turns:(\[[^\]]+\]|[^:/?]+)/i;

  // Chromium stalls the ICE gathering on `turns:rt.turns.goog` (-105 ERR_NAME_NOT_RESOLVED)
  // even when the same iceServer already offers raw IP `turn:` URLs. Drop those fake-ip
  // mapped `turns:<host>` entries so the direct IP transports are used instead.
  function dropFakeIpTurnsUrls(urls) {
    if (!Array.isArray(urls)) return urls;
    var hasIpTurn = false;
    for (var i = 0; i < urls.length; i++) {
      if (typeof urls[i] === 'string' && TURN_IP_LITERAL_RE.test(urls[i])) {
        hasIpTurn = true;
        break;
      }
    }
    if (!hasIpTurn) return urls;
    var kept = urls.filter(function(u) {
      if (typeof u !== 'string') return true;
      var m = u.match(TURNS_HOST_RE);
      if (!m) return true;
      var host = m[1].toLowerCase();
      return !window.__agIceIpMap[host];
    });
    return kept.length > 0 ? kept : urls;
  }

  function rewriteConfig(cfg) {
    if (!cfg || !cfg.iceServers) return cfg;
    var newCfg = Object.assign({}, cfg);
    newCfg.iceServers = cfg.iceServers.map(function(server) {
      var newServer = Object.assign({}, server);
      if (newServer.url) newServer.url = rewriteIceUrl(newServer.url);
      if (newServer.urls) {
        if (Array.isArray(newServer.urls)) {
          newServer.urls = dropFakeIpTurnsUrls(newServer.urls.map(rewriteIceUrl));
        } else {
          newServer.urls = rewriteIceUrl(newServer.urls);
        }
      }
      return newServer;
    });
    console.info('[AG-WebRTC-TUN] iceServers updated: ' + JSON.stringify(newCfg.iceServers.map(function(s) { return s.urls || s.url; })));
    return newCfg;
  }

  function wrap(OrigPC) {
    if (!OrigPC) return;
    function WrappedPC(config, constraints) {
      return new OrigPC(rewriteConfig(config), constraints);
    }
    WrappedPC.prototype = OrigPC.prototype;
    Object.setPrototypeOf(WrappedPC, OrigPC);
    
    var originalSetConfig = OrigPC.prototype.setConfiguration;
    OrigPC.prototype.setConfiguration = function(config) {
      return originalSetConfig.apply(this, [rewriteConfig(config)]);
    };

    return WrappedPC;
  }

  try {
    if (window.RTCPeerConnection) window.RTCPeerConnection = wrap(window.RTCPeerConnection);
    if (window.webkitRTCPeerConnection) window.webkitRTCPeerConnection = wrap(window.webkitRTCPeerConnection);
  } catch (e) {
    console.error('[AG-WebRTC-TUN] Init failed', e);
  }
})();
