// Se inyecta en la página y en TODOS sus reproductores incrustados (iframes) antes de que carguen.
// Avisa a CastWi cuando ve una lista HLS, un manifiesto DASH o un archivo de video, aunque su
// dirección no tenga la extensión típica: se reconoce por el tipo de contenido o por su texto.
(function () {
  if (window.__castwi) return;
  window.__castwi = 1;
  var B = window.CastWiBridge;
  if (!B) return;

  function abs(u) { try { return new URL(u, location.href).href; } catch (e) { return null; } }
  function enviar(u, t) {
    u = abs(u);
    if (!u || u.indexOf('http') !== 0) return;
    try { B.postMessage(JSON.stringify({ u: u, t: t || '', p: location.href })); } catch (e) {}
  }
  function revisar(u, ct, txt) {
    ct = (ct || '').toLowerCase();
    if (ct.indexOf('mpegurl') >= 0) return enviar(u, 'hls');
    if (ct.indexOf('dash+xml') >= 0) return enviar(u, 'dash');
    if (txt && txt.slice(0, 7) === '#EXTM3U') return enviar(u, 'hls');
    if (txt && txt.indexOf('<MPD') >= 0) return enviar(u, 'dash');
    if (ct.indexOf('video/') === 0) return enviar(u, 'video');
  }

  // Peticiones XHR (las usan hls.js, jwplayer, videojs…)
  var abrir = XMLHttpRequest.prototype.open, mandar = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (m, u) { this.__cw = u; return abrir.apply(this, arguments); };
  XMLHttpRequest.prototype.send = function () {
    var x = this;
    x.addEventListener('load', function () {
      try {
        var ct = x.getResponseHeader('content-type');
        var t = (x.responseType === '' || x.responseType === 'text') ? x.responseText : null;
        revisar(x.responseURL || x.__cw, ct, t ? t.slice(0, 4000) : null);
      } catch (e) {}
    });
    return mandar.apply(this, arguments);
  };

  // fetch()
  var f = window.fetch;
  if (f) {
    window.fetch = function (entrada) {
      return f.apply(this, arguments).then(function (r) {
        try {
          var ct = (r.headers.get('content-type') || '').toLowerCase();
          var len = parseInt(r.headers.get('content-length') || '0', 10);
          var u = r.url || (typeof entrada === 'string' ? entrada : (entrada && entrada.url));
          if (ct.indexOf('mpegurl') >= 0 || ct.indexOf('dash') >= 0 || ct.indexOf('video/') === 0) {
            revisar(u, ct, null);
          } else if ((ct === '' || ct.indexOf('text') >= 0 || ct.indexOf('octet') >= 0 || ct.indexOf('json') >= 0) && (!len || len < 500000)) {
            r.clone().text().then(function (t) { revisar(u, '', t.slice(0, 4000)); }).catch(function () {});
          }
        } catch (e) {}
        return r;
      });
    };
  }

  // <video src="..."> y reproducciones directas
  try {
    var d = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
    if (d && d.set) {
      Object.defineProperty(HTMLMediaElement.prototype, 'src', {
        get: d.get,
        set: function (v) { if (v && String(v).indexOf('blob:') !== 0) enviar(v, 'video'); return d.set.call(this, v); },
        configurable: true
      });
    }
  } catch (e) {}
  document.addEventListener('play', function (e) {
    var v = e.target;
    if (v && v.currentSrc && v.currentSrc.indexOf('blob:') !== 0) enviar(v.currentSrc, 'video');
  }, true);
})();
