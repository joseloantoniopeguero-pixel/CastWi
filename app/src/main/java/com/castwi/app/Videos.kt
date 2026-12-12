package com.castwi.app

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.NotificationOptions

/** Configura Chromecast con el reproductor estándar de Google: no hace falta instalar nada en el deco. */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions {
        val noti = NotificationOptions.Builder()
            .setTargetActivityClassName(MainActivity::class.java.name)
            .build()
        val media = CastMediaOptions.Builder()
            .setNotificationOptions(noti)
            .build()
        return CastOptions.Builder()
            .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
            .setCastMediaOptions(media)
            .setStopReceiverApplicationWhenEndingSession(true)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

data class VideoEncontrado(val url: String, val pagina: String, val tipo: String, val titulo: String) {
    val etiqueta: String
        get() = when (tipo) {
            TIPO_HLS -> "Transmisión HLS (la más habitual en películas)"
            TIPO_DASH -> "Transmisión DASH"
            else -> "Archivo de video (${url.substringBefore('?').substringAfterLast('.').uppercase()})"
        }
}

const val TIPO_HLS = "application/x-mpegURL"
const val TIPO_DASH = "application/dash+xml"

object Detector {
    private val extensiones = Regex("\\.(m3u8|mpd|mp4|webm|m4v|mov|mkv)(\\?|#|$)", RegexOption.IGNORE_CASE)

    /** Fragmentos sueltos de una transmisión: no sirven por sí solos. */
    private val fragmentos = Regex("(\\.ts|\\.m4s|\\.aac|seg-\\d+|segment|chunk|frag\\(|/range/)", RegexOption.IGNORE_CASE)

    fun tipoDe(url: String): String? {
        val sin = url.substringBefore('#')
        val m = extensiones.find(sin) ?: return null
        return when (m.groupValues[1].lowercase()) {
            "m3u8" -> TIPO_HLS
            "mpd" -> TIPO_DASH
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> "video/mp4"
        }
    }

    fun esVideo(url: String): Boolean {
        if (!url.startsWith("http")) return false
        val t = tipoDe(url) ?: return false
        // Los mp4 muy fragmentados por rangos suelen ser anuncios o trozos; los aceptamos igual salvo fragmentos claros.
        return t == TIPO_HLS || t == TIPO_DASH || !fragmentos.containsMatchIn(url.substringBefore('?'))
    }

    /** Clave para no repetir el mismo video con distintos parámetros. */
    fun clave(url: String): String = url.substringBefore('?').substringBefore('#')
}

/** Lista corta de dominios de publicidad y ventanas emergentes que se bloquean en el navegador. */
object Bloqueo {
    private val dominios = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
        "google-analytics.com", "googletagmanager.com", "popads.net", "popcash.net", "propellerads.com",
        "exoclick.com", "exosrv.com", "adsterra.com", "juicyads.com", "trafficjunky.net", "onclickads.net",
        "mgid.com", "taboola.com", "outbrain.com", "hilltopads.net", "adcash.com", "a-ads.com",
        "adnxs.com", "criteo.com", "rubiconproject.com", "pubmatic.com", "openx.net", "zedo.com",
        "revcontent.com", "clickadu.com", "admaven.com", "ad-maven.com", "monetag.com", "pushame.com",
        "richpush.co", "evadav.com", "bidvertiser.com", "yllix.com", "adskeeper.com", "realsrv.com",
        "magsrv.com", "tsyndicate.com", "dtscout.com", "histats.com", "onclckmn.com", "acint.net"
    )

    fun bloquear(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return dominios.any { h == it || h.endsWith(".$it") }
    }
}
