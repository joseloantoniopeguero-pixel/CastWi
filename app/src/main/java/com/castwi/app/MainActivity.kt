package com.castwi.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var url: EditText
    private lateinit var progreso: ProgressBar
    private lateinit var botonVideos: TextView
    private lateinit var castButton: MediaRouteButton
    private lateinit var mando: LinearLayout
    private lateinit var mandoTitulo: TextView
    private lateinit var barra: SeekBar
    private lateinit var tiempo: TextView
    private lateinit var duracion: TextView
    private lateinit var playPausa: TextView
    private lateinit var pantallaCompleta: FrameLayout

    private var castContext: CastContext? = null
    private val videos = LinkedHashMap<String, VideoEncontrado>()
    @Volatile private var paginaActual = ""
    @Volatile private var tituloActual = ""
    private var videoPendiente: VideoEncontrado? = null
    private var videoActual: VideoEncontrado? = null
    private var usandoPuente = true
    private var arrastrando = false
    private var vistaCompleta: View? = null
    private var callbackCompleta: WebChromeClient.CustomViewCallback? = null
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("castwi", MODE_PRIVATE) }

    private val INICIO = "castwi://inicio"

    // ------------------------------------------------------------------ ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        web = findViewById(R.id.web)
        url = findViewById(R.id.url)
        progreso = findViewById(R.id.progreso)
        botonVideos = findViewById(R.id.botonVideos)
        castButton = findViewById(R.id.castButton)
        mando = findViewById(R.id.mando)
        mandoTitulo = findViewById(R.id.mandoTitulo)
        barra = findViewById(R.id.barra)
        tiempo = findViewById(R.id.tiempo)
        duracion = findViewById(R.id.duracion)
        playPausa = findViewById(R.id.playPausa)
        pantallaCompleta = findViewById(R.id.pantallaCompleta)

        // Android 15 dibuja la app debajo de las barras del sistema: se deja su espacio (y el del teclado).
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.contenido)) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        try {
            castContext = CastContext.getSharedInstance(this)
            CastButtonFactory.setUpMediaRouteButton(applicationContext, castButton)
        } catch (e: Exception) {
            castButton.visibility = View.GONE
            Toast.makeText(this, "Este móvil necesita los servicios de Google Play para transmitir", Toast.LENGTH_LONG).show()
        }

        configurarWeb()
        configurarControles()

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    vistaCompleta != null -> salirPantallaCompleta()
                    web.canGoBack() -> web.goBack()
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        when {
            enlaceCompartido(intent) != null -> cargar(enlaceCompartido(intent)!!)
            savedInstanceState != null -> web.restoreState(savedInstanceState)
            else -> inicio()
        }
        if (!prefs.getBoolean("ayudaVista", false)) {
            prefs.edit().putBoolean("ayudaVista", true).apply()
            handler.postDelayed({ ayuda() }, 600)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        enlaceCompartido(intent)?.let { cargar(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        castContext?.sessionManager?.addSessionManagerListener(sesiones, CastSession::class.java)
        engancharCliente()
        actualizarMando()
        handler.post(escaneo)
    }

    override fun onPause() {
        castContext?.sessionManager?.removeSessionManagerListener(sesiones, CastSession::class.java)
        handler.removeCallbacks(escaneo)
        super.onPause()
    }

    private fun enlaceCompartido(i: Intent?): String? {
        if (i?.action != Intent.ACTION_SEND) return null
        val texto = i.getStringExtra(Intent.EXTRA_TEXT) ?: return null
        return Regex("https?://\\S+").find(texto)?.value
    }

    // ------------------------------------------------------------------ navegador

    @SuppressLint("SetJavaScriptEnabled")
    private fun configurarWeb() {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            mediaPlaybackRequiresUserGesture = true
        }
        Puente.userAgent = web.settings.userAgentString
        instalarDetectorProfundo()
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (Bloqueo.bloquear(u.host)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                val s = u.toString()
                if (Detector.esVideo(s)) registrar(s, request.requestHeaders["Referer"] ?: paginaActual)
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                // Bloquea saltos a otras apps (intent://, market://) y a dominios de publicidad
                if (u.scheme != "http" && u.scheme != "https") return true
                if (Bloqueo.bloquear(u.host)) return true
                if (request.isForMainFrame && Detector.esVideo(u.toString())) {
                    registrar(u.toString(), paginaActual)
                    mostrarVideos()
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView, u: String, favicon: Bitmap?) {
                if (u.startsWith("data:") || u.startsWith("about:")) return
                if (Detector.clave(u) != Detector.clave(paginaActual)) {
                    synchronized(videos) { videos.clear() }
                    actualizarBoton()
                }
                paginaActual = u
                if (!url.hasFocus()) url.setText(u)
                progreso.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView, u: String) {
                progreso.visibility = View.GONE
                tituloActual = view.title ?: ""
                buscarEnPagina()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progreso.progress = newProgress
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                tituloActual = title ?: ""
            }

            // Ventanas emergentes: se "absorben" en una vista invisible que no carga nada.
            // El reproductor cree que la ventana se abrió (muchos no arrancan si no) y tú no ves publicidad.
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
                val fantasma = WebView(this@MainActivity)
                fantasma.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean = true
                }
                val transporte = resultMsg.obj as? WebView.WebViewTransport ?: return false
                transporte.webView = fantasma
                resultMsg.sendToTarget()
                handler.postDelayed({ try { fantasma.destroy() } catch (_: Exception) {} }, 8000)
                return true
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                vistaCompleta = view
                callbackCompleta = callback
                pantallaCompleta.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                pantallaCompleta.visibility = View.VISIBLE
            }

            override fun onHideCustomView() = salirPantallaCompleta()
        }
    }

    /** Detector profundo: mira dentro de la página y de todos sus reproductores incrustados. */
    private fun instalarDetectorProfundo() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) return
        try {
            WebViewCompat.addWebMessageListener(web, "CastWiBridge", setOf("*")) { _, mensaje, _, _, _ ->
                try {
                    val o = JSONObject(mensaje.data ?: return@addWebMessageListener)
                    val u = o.getString("u")
                    val tipo = when (o.optString("t")) {
                        "hls" -> TIPO_HLS
                        "dash" -> TIPO_DASH
                        else -> Detector.tipoDe(u) ?: "video/mp4"
                    }
                    registrar(u, o.optString("p").ifBlank { paginaActual }, tipo)
                } catch (_: Exception) {}
            }
            val js = assets.open("detector.js").bufferedReader().use { it.readText() }
            WebViewCompat.addDocumentStartJavaScript(web, js, setOf("*"))
        } catch (_: Exception) {}
    }

    private fun salirPantallaCompleta() {
        pantallaCompleta.removeAllViews()
        pantallaCompleta.visibility = View.GONE
        callbackCompleta?.onCustomViewHidden()
        vistaCompleta = null
        callbackCompleta = null
    }

    private fun cargar(texto: String) {
        val t = texto.trim()
        if (t.isEmpty()) return
        val destino = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> "https://www.google.com/search?q=" + Uri.encode(t)
        }
        web.loadUrl(destino)
        url.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(url.windowToken, 0)
    }

    private fun inicio() {
        paginaActual = INICIO
        url.setText("")
        val html = """
            <html><head><meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              body{background:#111;color:#eee;font-family:sans-serif;padding:24px;line-height:1.5}
              h1{color:#FF7900;margin-bottom:4px} .p{background:#1c1c1c;border-radius:14px;padding:14px;margin:12px 0}
              b{color:#FF7900}
            </style></head><body>
            <h1>CastWi</h1><p>Ve en tu tele los videos de cualquier página web.</p>
            <div class="p"><b>1.</b> Escribe arriba la página donde ves la película.</div>
            <div class="p"><b>2.</b> Dale <b>play</b> al video en la página. Aparecerá el botón naranja <b>🎬 Enviar a la tele</b>.</div>
            <div class="p"><b>3.</b> Toca el botón, elige tu deco Orange y listo. Puedes bloquear el móvil.</div>
            <div class="p">Si una página no funciona, usa <b>📱➜📺</b> abajo para duplicar la pantalla completa.</div>
            </body></html>
        """.trimIndent()
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    private fun registrar(u: String, pagina: String, tipoForzado: String? = null) {
        val clave = Detector.clave(u)
        val tipo = tipoForzado ?: Detector.tipoDe(u) ?: return
        val nuevo: Boolean
        synchronized(videos) {
            nuevo = !videos.containsKey(clave)
            if (nuevo) videos[clave] = VideoEncontrado(u, pagina.takeIf { it.startsWith("http") } ?: paginaActual, tipo, tituloActual)
        }
        if (nuevo) runOnUiThread { actualizarBoton() }
    }

    /** Busca etiquetas <video> en la página por si el video no pasó por la red interceptada. */
    private fun buscarEnPagina() {
        val js = "(function(){try{return JSON.stringify(Array.from(document.querySelectorAll('video,video source')).map(function(v){return v.currentSrc||v.src}).filter(function(s){return s&&s.indexOf('http')===0}))}catch(e){return '[]'}})()"
        web.evaluateJavascript(js) { r ->
            try {
                val limpio = if (r.startsWith("\"")) JSONArray("[$r]").getString(0) else r
                val arr = JSONArray(limpio)
                for (i in 0 until arr.length()) {
                    val s = arr.getString(i)
                    if (Detector.tipoDe(s) != null) registrar(s, paginaActual)
                }
            } catch (_: Exception) {}
        }
    }

    private val escaneo = object : Runnable {
        override fun run() {
            if (paginaActual.startsWith("http")) buscarEnPagina()
            handler.postDelayed(this, 3000)
        }
    }

    private fun listaVideos(): List<VideoEncontrado> = synchronized(videos) {
        videos.values.sortedBy { if (it.tipo == TIPO_HLS) 0 else if (it.tipo == TIPO_DASH) 1 else 2 }
    }

    private fun actualizarBoton() {
        val n = synchronized(videos) { videos.size }
        botonVideos.visibility = if (n > 0) View.VISIBLE else View.GONE
        botonVideos.text = if (n == 1) "🎬 Enviar a la tele" else "🎬 Enviar a la tele ($n)"
    }

    private fun mostrarVideos() {
        val lista = listaVideos()
        if (lista.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Todavía no hay videos")
                .setMessage("Dale play al video en la página: en cuanto empiece a cargar, la app lo detecta.\n\nSi la página no deja detectarlo, usa 📱➜📺 para duplicar la pantalla.")
                .setPositiveButton("Entendido", null).show()
            return
        }
        if (lista.size == 1) { enviar(lista[0]); return }
        val textos = lista.mapIndexed { i, v ->
            (if (i == 0) "⭐ " else "") + v.etiqueta + "\n" + (Uri.parse(v.url).host ?: "")
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Elige el video")
            .setItems(textos) { _, i -> enviar(lista[i]) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ------------------------------------------------------------------ Chromecast

    private fun sesion(): CastSession? = castContext?.sessionManager?.currentCastSession?.takeIf { it.isConnected }

    private fun cliente(): RemoteMediaClient? = sesion()?.remoteMediaClient

    private fun enviar(v: VideoEncontrado, puente: Boolean = prefs.getBoolean("puente", true)) {
        if (castContext == null) {
            Toast.makeText(this, "Transmitir necesita los servicios de Google Play", Toast.LENGTH_LONG).show(); return
        }
        val s = sesion()
        if (s == null) {
            videoPendiente = v
            Toast.makeText(this, "Elige tu deco Orange en la lista", Toast.LENGTH_LONG).show()
            castButton.performClick()
            return
        }
        // El DASH no se puede reescribir en el puente: se envía directo.
        val viaPuente = puente && v.tipo != TIPO_DASH
        val direccion = if (viaPuente) {
            if (!Puente.iniciar(this)) {
                Toast.makeText(this, "Conecta el móvil al mismo WiFi que el deco", Toast.LENGTH_LONG).show(); return
            }
            ProxyService.iniciar(this)
            Puente.urlPara(v.url, v.pagina)
        } else v.url
        usandoPuente = viaPuente

        web.evaluateJavascript("document.querySelectorAll('video').forEach(function(x){try{x.pause()}catch(e){}})", null)

        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, v.titulo.ifBlank { "Video" })
            putString(MediaMetadata.KEY_SUBTITLE, Uri.parse(v.pagina).host ?: "CastWi")
        }
        val info = MediaInfo.Builder(direccion)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(v.tipo)
            .setMetadata(meta)
            .build()
        val pedido = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build()
        videoActual = v
        engancharCliente()
        mando.visibility = View.VISIBLE
        mandoTitulo.text = "Cargando en la tele… ${v.titulo}"
        s.remoteMediaClient?.load(pedido)?.setResultCallback { r ->
            if (r.status.isSuccess) {
                mandoTitulo.text = "📺 ${v.titulo.ifBlank { "Reproduciendo en la tele" }}"
            } else {
                falloAlEnviar(v, viaPuente)
            }
        }
    }

    private fun falloAlEnviar(v: VideoEncontrado, conPuente: Boolean) {
        mando.visibility = View.GONE
        AlertDialog.Builder(this)
            .setTitle("La tele no pudo abrir este video")
            .setMessage(
                "Puede pasar si la web protege el video o usa un formato que Chromecast no admite.\n\n" +
                    "• Prueba el otro modo de envío.\n• Si hay varios videos, prueba otro de la lista (a veces el primero es un anuncio).\n• Como último recurso, duplica la pantalla."
            )
            .setPositiveButton(if (conPuente) "Enviar directo" else "Enviar a través del móvil") { _, _ -> enviar(v, !conPuente) }
            .setNeutralButton("Duplicar pantalla") { _, _ -> duplicarPantalla() }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private val progresoListener = RemoteMediaClient.ProgressListener { pos, dur ->
        if (dur > 0) {
            barra.max = (dur / 1000).toInt()
            if (!arrastrando) barra.progress = (pos / 1000).toInt()
            tiempo.text = fmt(pos)
            duracion.text = fmt(dur)
        }
    }

    private val estadoCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = actualizarMando()
    }

    private var clienteEnganchado: RemoteMediaClient? = null

    private fun engancharCliente() {
        val c = cliente() ?: return
        if (c === clienteEnganchado) return
        clienteEnganchado?.let { it.removeProgressListener(progresoListener); it.unregisterCallback(estadoCallback) }
        c.addProgressListener(progresoListener, 1000)
        c.registerCallback(estadoCallback)
        clienteEnganchado = c
    }

    private fun actualizarMando() {
        val c = cliente()
        val estado = c?.playerState ?: MediaStatus.PLAYER_STATE_UNKNOWN
        val activo = c != null && c.hasMediaSession() && estado != MediaStatus.PLAYER_STATE_IDLE
        if (activo) {
            mando.visibility = View.VISIBLE
            playPausa.text = if (estado == MediaStatus.PLAYER_STATE_PLAYING) "⏸" else "▶"
            c?.mediaInfo?.metadata?.getString(MediaMetadata.KEY_TITLE)?.let { mandoTitulo.text = "📺 $it" }
            if (estado == MediaStatus.PLAYER_STATE_BUFFERING) mandoTitulo.text = "⏳ Cargando en la tele…"
        } else if (c != null && estado == MediaStatus.PLAYER_STATE_IDLE && c.idleReason == MediaStatus.IDLE_REASON_ERROR) {
            videoActual?.let { falloAlEnviar(it, usandoPuente) }
        } else if (c == null || estado == MediaStatus.PLAYER_STATE_IDLE) {
            if (mandoTitulo.text?.startsWith("Cargando") != true) mando.visibility = View.GONE
        }
    }

    private val sesiones = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            engancharCliente()
            videoPendiente?.let { v -> videoPendiente = null; enviar(v) }
        }
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) { engancharCliente(); actualizarMando() }
        override fun onSessionEnded(session: CastSession, error: Int) {
            clienteEnganchado = null
            mando.visibility = View.GONE
            ProxyService.parar(this@MainActivity)
        }
        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            Toast.makeText(this@MainActivity, "No se pudo conectar con el deco", Toast.LENGTH_LONG).show()
        }
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun saltar(deltaMs: Long) {
        val c = cliente() ?: return
        val destino = (c.approximateStreamPosition + deltaMs).coerceAtLeast(0)
        c.seek(MediaSeekOptions.Builder().setPosition(destino).build())
    }

    // ------------------------------------------------------------------ controles

    private fun configurarControles() {
        url.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                cargar(url.text.toString()); true
            } else false
        }
        findViewById<TextView>(R.id.recargar).setOnClickListener { if (paginaActual.startsWith("http")) web.reload() }
        botonVideos.setOnClickListener { mostrarVideos() }
        findViewById<TextView>(R.id.navAtras).setOnClickListener { if (web.canGoBack()) web.goBack() }
        findViewById<TextView>(R.id.navAdelante).setOnClickListener { if (web.canGoForward()) web.goForward() }
        findViewById<TextView>(R.id.navInicio).setOnClickListener { inicio() }
        findViewById<TextView>(R.id.navDuplicar).setOnClickListener { duplicarPantalla() }
        findViewById<TextView>(R.id.navAyuda).setOnClickListener { ayuda() }

        playPausa.setOnClickListener { cliente()?.togglePlayback() }
        findViewById<TextView>(R.id.atras10).setOnClickListener { saltar(-10_000) }
        findViewById<TextView>(R.id.adelante30).setOnClickListener { saltar(30_000) }
        findViewById<TextView>(R.id.detener).setOnClickListener {
            cliente()?.stop()
            ProxyService.parar(this)
            mando.visibility = View.GONE
        }
        barra.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) tiempo.text = fmt(p * 1000L) }
            override fun onStartTrackingTouch(sb: SeekBar) { arrastrando = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                arrastrando = false
                cliente()?.seek(MediaSeekOptions.Builder().setPosition(sb.progress * 1000L).build())
            }
        })
    }

    private fun duplicarPantalla() {
        AlertDialog.Builder(this)
            .setTitle("📱➜📺 Duplicar pantalla")
            .setMessage(
                "Muestra en la tele todo lo que ves en el móvil (sirve para cualquier app o página).\n\n" +
                    "Se abrirán los ajustes de transmisión: elige tu deco Orange.\n\n" +
                    "En Xiaomi también puedes bajar la barra de notificaciones y tocar \"Transmitir\".\n\n" +
                    "Para películas es mejor el botón 🎬: la calidad es mayor y no gasta batería."
            )
            .setPositiveButton("Abrir") { _, _ ->
                val opciones = listOf(Intent("android.settings.CAST_SETTINGS"), Intent(Settings.ACTION_WIRELESS_SETTINGS))
                for (i in opciones) {
                    try { startActivity(i); return@setPositiveButton } catch (_: Exception) {}
                }
                Toast.makeText(this, "Busca \"Transmitir\" en los ajustes rápidos", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun ayuda() {
        val puente = prefs.getBoolean("puente", true)
        AlertDialog.Builder(this)
            .setTitle("Cómo usar CastWi")
            .setMessage(
                "1. El móvil y el deco Orange deben estar en el mismo WiFi.\n\n" +
                    "2. Abre la página de la película y dale play.\n\n" +
                    "3. Toca 🎬 Enviar a la tele y elige el deco.\n\n" +
                    "4. Controla la película con el mando de abajo. Puedes bloquear el móvil.\n\n" +
                    "Si no funciona: prueba otro video de la lista, cambia el modo de envío o duplica la pantalla con 📱➜📺.\n\n" +
                    "Nota: las plataformas con protección (Netflix, Disney+, Prime Video…) no se pueden enviar desde aquí: usa su propia app, que ya trae el botón de transmitir.\n\n" +
                    "Modo de envío actual: " + (if (puente) "a través del móvil (recomendado)" else "directo")
            )
            .setPositiveButton("Entendido", null)
            .setNeutralButton(if (puente) "Usar envío directo" else "Usar envío por el móvil") { _, _ ->
                prefs.edit().putBoolean("puente", !puente).apply()
                Toast.makeText(this, "Modo cambiado", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
}
