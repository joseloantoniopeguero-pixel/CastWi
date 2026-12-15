package com.castwi.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.webkit.CookieManager
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Pequeño servidor HTTP dentro del móvil. El deco le pide el video al móvil y el móvil lo pide a la web
 * con las mismas cabeceras que el navegador (Referer, cookies, User-Agent). Así funcionan videos que
 * la web solo entrega a su propia página, y se añade CORS, que Chromecast exige para HLS.
 */
object Puente {
    const val PUERTO = 8089
    @Volatile var userAgent: String = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    private var server: ServerSocket? = null
    private val hilos = Executors.newCachedThreadPool()
    private var ip: String? = null
    /** Clave secreta de cada transmisión: sin ella el puente no atiende a nadie más de la WiFi. */
    @Volatile private var clave: String = nuevaClave()

    private fun nuevaClave(): String {
        val b = ByteArray(16); java.security.SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun claveValida(dada: String?): Boolean =
        dada != null && java.security.MessageDigest.isEqual(dada.toByteArray(), clave.toByteArray())

    val activo: Boolean get() = server?.isClosed == false

    fun ipLocal(ctx: Context): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }

    @Synchronized
    fun iniciar(ctx: Context): Boolean {
        ip = ipLocal(ctx) ?: return false
        if (activo) return true
        clave = nuevaClave()
        return try {
            val s = ServerSocket(PUERTO)
            server = s
            Thread {
                while (!s.isClosed) {
                    try {
                        val c = s.accept()
                        hilos.execute { atender(c) }
                    } catch (_: Exception) {}
                }
            }.apply { isDaemon = true; name = "puente" }.start()
            true
        } catch (e: Exception) {
            false
        }
    }

    @Synchronized
    fun detener() {
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun urlPara(original: String, referer: String?): String =
        "http://$ip:$PUERTO/p?k=$clave&u=${enc(original)}" + (if (!referer.isNullOrBlank()) "&r=${enc(referer)}" else "")

    // ------------------------------------------------------------------ HTTP mínimo

    private fun leerLinea(ins: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = ins.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 16_384) return null
        }
    }

    private fun cors(out: StringBuilder) {
        out.append("Access-Control-Allow-Origin: *\r\n")
        out.append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
        out.append("Access-Control-Allow-Headers: *\r\n")
        out.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
    }

    private fun responderError(out: OutputStream, codigo: Int, msg: String) {
        val cuerpo = msg.toByteArray()
        val h = StringBuilder("HTTP/1.1 $codigo Error\r\nContent-Type: text/plain\r\nContent-Length: ${cuerpo.size}\r\nConnection: close\r\n")
        cors(h); h.append("\r\n")
        out.write(h.toString().toByteArray()); out.write(cuerpo); out.flush()
    }

    private fun atender(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 30_000
                val ins = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val primera = leerLinea(ins) ?: return
                val partes = primera.split(" ")
                if (partes.size < 2) return
                val metodo = partes[0]
                val ruta = partes[1]
                val cabeceras = HashMap<String, String>()
                while (true) {
                    val l = leerLinea(ins) ?: break
                    if (l.isEmpty()) break
                    val i = l.indexOf(':')
                    if (i > 0) cabeceras[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                if (metodo == "OPTIONS") {
                    val h = StringBuilder("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n"); cors(h); h.append("\r\n")
                    out.write(h.toString().toByteArray()); out.flush(); return
                }
                val q = Uri.parse("http://x$ruta")
                if (!claveValida(q.getQueryParameter("k"))) { responderError(out, 403, "Acceso denegado"); return }
                val destino = q.getQueryParameter("u") ?: run { responderError(out, 400, "Falta la URL"); return }
                val esquema = Uri.parse(destino).scheme?.lowercase()
                if (esquema != "http" && esquema != "https") { responderError(out, 400, "URL no permitida"); return }
                val referer = q.getQueryParameter("r")
                reenviar(destino, referer, cabeceras["range"], metodo == "HEAD", out)
            } catch (_: Exception) {
            }
        }
    }

    private fun esPlaylist(url: String, tipo: String?): Boolean =
        url.substringBefore('?').lowercase().endsWith(".m3u8") || (tipo?.lowercase()?.contains("mpegurl") == true)

    private fun reenviar(destino: String, referer: String?, rango: String?, soloCabeceras: Boolean, out: OutputStream) {
        val con = (URL(destino).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", userAgent)
            if (!referer.isNullOrBlank()) {
                setRequestProperty("Referer", referer)
                try {
                    val r = URL(referer); setRequestProperty("Origin", "${r.protocol}://${r.authority}")
                } catch (_: Exception) {}
            }
            CookieManager.getInstance().getCookie(destino)?.let { setRequestProperty("Cookie", it) }
            if (rango != null) setRequestProperty("Range", rango)
        }
        val codigo = try { con.responseCode } catch (e: Exception) { responderError(out, 502, "No se pudo abrir el video"); return }
        val tipo = con.contentType
        if (codigo >= 400) { responderError(out, codigo, "La web respondió $codigo"); con.disconnect(); return }

        // Algunas webs entregan la lista HLS como "texto" o con otra extensión: se reconoce por su contenido.
        val entrada = BufferedInputStream(con.inputStream, 64 * 1024)
        var pareceLista = false
        if (codigo == 200) {
            entrada.mark(16)
            val cabeza = ByteArray(7)
            var leidos = 0
            while (leidos < 7) {
                val n = entrada.read(cabeza, leidos, 7 - leidos)
                if (n <= 0) break
                leidos += n
            }
            pareceLista = leidos == 7 && String(cabeza) == "#EXTM3U"
            entrada.reset()
        }

        if (esPlaylist(destino, tipo) || pareceLista) {
            val texto = entrada.bufferedReader().readText()
            val base = con.url // URL final tras redirecciones
            val cuerpo = reescribirPlaylist(texto, base, referer).toByteArray()
            val h = StringBuilder("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${cuerpo.size}\r\nCache-Control: no-cache\r\nConnection: close\r\n")
            cors(h); h.append("\r\n")
            out.write(h.toString().toByteArray())
            if (!soloCabeceras) out.write(cuerpo)
            out.flush(); con.disconnect(); return
        }

        val h = StringBuilder("HTTP/1.1 $codigo ${if (codigo == 206) "Partial Content" else "OK"}\r\n")
        h.append("Content-Type: ${tipo ?: "application/octet-stream"}\r\n")
        con.getHeaderField("Content-Length")?.let { h.append("Content-Length: $it\r\n") }
        con.getHeaderField("Content-Range")?.let { h.append("Content-Range: $it\r\n") }
        h.append("Accept-Ranges: bytes\r\nConnection: close\r\n")
        cors(h); h.append("\r\n")
        out.write(h.toString().toByteArray())
        if (!soloCabeceras) {
            entrada.use { it.copyTo(out, 64 * 1024) }
        }
        out.flush()
        con.disconnect()
    }

    private val atributoUri = Regex("URI=\"([^\"]+)\"")

    /** Cambia cada dirección de la lista HLS para que también pase por el puente. */
    fun reescribirPlaylist(texto: String, base: URL, referer: String?): String =
        texto.lines().joinToString("\n") { linea ->
            val t = linea.trim()
            when {
                t.isEmpty() -> linea
                t.startsWith("#") -> atributoUri.replace(linea) { m ->
                    "URI=\"" + urlPara(URL(base, m.groupValues[1]).toString(), referer) + "\""
                }
                else -> urlPara(URL(base, t).toString(), referer)
            }
        }

    @Suppress("unused")
    private fun dec(s: String) = URLDecoder.decode(s, "UTF-8")
}

/** Mantiene vivo el puente aunque bloquees el móvil mientras ves la película. */
class ProxyService : Service() {
    private var bloqueo: PowerManager.WakeLock? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACCION_PARAR) {
            Puente.detener(); stopSelf(); return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CANAL, "Transmisión", NotificationManager.IMPORTANCE_LOW))
        }
        val abrir = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val parar = PendingIntent.getService(this, 1, Intent(this, ProxyService::class.java).setAction(ACCION_PARAR), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = Notification.Builder(this, CANAL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("CastWi está enviando video a la tele")
            .setContentText("Puedes bloquear el móvil. Mantén el WiFi encendido.")
            .setContentIntent(abrir)
            .addAction(Notification.Action.Builder(null, "Detener", parar).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(ID, n)

        Puente.iniciar(this)
        if (bloqueo == null) {
            bloqueo = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "castwi:puente").apply { acquire(4 * 60 * 60 * 1000L) }
        }
        if (wifi == null) {
            @Suppress("DEPRECATION")
            wifi = (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager)
                .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "castwi:wifi").apply { acquire() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Puente.detener()
        try { bloqueo?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        const val CANAL = "transmision"
        const val ID = 7
        const val ACCION_PARAR = "parar"

        fun iniciar(ctx: Context) {
            val i = Intent(ctx, ProxyService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun parar(ctx: Context) {
            ctx.stopService(Intent(ctx, ProxyService::class.java))
        }
    }
}
