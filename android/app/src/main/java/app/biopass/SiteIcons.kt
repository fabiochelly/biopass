package app.biopass

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import app.biopass.core.Api
import app.biopass.core.ApiError
import app.biopass.core.Domains
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Récupération de l'icône d'un site par le relais `favicon` du serveur, comme `fetchIcons` /
 * `iconFromBlob` de core.js : PNG carré de [SIZE] px en data URL + ton (« dark », « light » ou "").
 * Les formats illisibles ici (SVG) sont laissés au site web et à l'extension.
 */
object SiteIcons {
    const val SIZE = 128
    /** ICON_VERSION de core.js (et ICON_REVISED : domaines repris après coup). */
    private const val VERSION = 6
    private val REVISED = mapOf("nespresso.com" to 7)

    fun wanted(host: String) = REVISED[Domains.baseDomain(host)] ?: VERSION

    class Fetched(val host: String, val icon: String, val tone: String, val bitmap: Bitmap)

    private val exec = Executors.newFixedThreadPool(2)

    /**
     * Télécharge en arrière-plan ; [done] est appelé sur le thread UI (null : pas d'icône, format
     * illisible, hors ligne…). Le Future renvoie le même résultat (pour l'attendre à l'enregistrement).
     */
    fun fetchAsync(host: String, done: (Fetched?) -> Unit): Future<Fetched?> = exec.submit(Callable {
        val r = try {
            val v = Session.vault
            if (v.api.token == null) null else fetch(v.api, host)
        } catch (e: Exception) {
            null
        }
        Session.main.post { done(r) }
        r
    })

    fun fetch(api: Api, host: String): Fetched? {
        val (type, bytes) = try {
            api.blob("favicon", "&url=" + app.biopass.core.Server.encodeURIComponent("https://$host")) ?: return null
        } catch (e: ApiError) {
            return null
        }
        if (type == "image/svg+xml") return null
        val img = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return normalize(img)?.let { (bmp, tone) -> Fetched(host, toDataUrl(bmp), tone, bmp) }
    }

    /** Ajoute l'icône [f] à l'entrée [data] (si elle correspond toujours à son premier site). */
    fun apply(data: JSONObject, f: Fetched): JSONObject {
        val uris = data.optJSONArray("uris")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        if (Domains.iconHost(uris) != f.host) return data
        data.put("icon", f.icon)
        if (f.tone.isEmpty()) data.remove("iconTone") else data.put("iconTone", f.tone)
        data.put("iconV", wanted(f.host))
        data.remove("iconTry")
        return data
    }

    private fun toDataUrl(b: Bitmap): String {
        val out = java.io.ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.PNG, 100, out)
        return "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(out.toByteArray())
    }

    /** Image → (carré SIZE × SIZE, ton) ; null si vide ou quasi transparente. */
    private fun normalize(img: Bitmap): Pair<Bitmap, String>? {
        var src = img
        var w = img.width
        var h = img.height
        if (w <= 0 || h <= 0) return null
        val s = SIZE
        if (maxOf(w, h) < s / 1.4 && w * h <= 4096) {
            // petite source à aplats (peu de couleurs) : Scale2x successifs avant le lissage final
            var px = IntArray(w * h).also { img.getPixels(it, 0, w, 0, 0, w, h) }
            if (px.toSet().size <= 48) {
                while (maxOf(w, h) < s / 1.4) {
                    px = scale2x(px, w, h)
                    w *= 2
                    h *= 2
                }
                src = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            }
        }
        // grande source : réductions de moitié successives (lissage correct, comme imageSmoothingQuality high)
        while (minOf(src.width, src.height) >= 4 * s) {
            src = Bitmap.createScaledBitmap(src, src.width / 2, src.height / 2, true)
        }
        w = src.width
        h = src.height
        val out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val k = minOf(s.toFloat() / w, s.toFloat() / h)
        val dw = w * k
        val dh = h * k
        Canvas(out).drawBitmap(src, Rect(0, 0, w, h), RectF((s - dw) / 2, (s - dh) / 2, (s + dw) / 2, (s + dh) / 2),
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        val px = IntArray(s * s).also { out.getPixels(it, 0, s, 0, 0, s, s) }
        var visible = 0
        var lum = 0.0
        for (c in px) {
            if ((c ushr 24) > 128) {
                visible++
                lum += 0.2126 * ((c shr 16) and 255) + 0.7152 * ((c shr 8) and 255) + 0.0722 * (c and 255)
            }
        }
        if (visible < 40) return null
        lum /= visible * 255.0
        val transparent = (px[0] ushr 24) < 30 && (px[s - 1] ushr 24) < 30 && (px[s * s - 1] ushr 24) < 30
        val tone = if (transparent && lum < 0.22) "dark" else if (transparent && lum > 0.85) "light" else ""
        return out to tone
    }

    /** Scale2x (EPX) : double la taille en préservant les contours. */
    private fun scale2x(src: IntArray, w: Int, h: Int): IntArray {
        val ww = w * 2
        val dst = IntArray(ww * h * 2)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = src[y * w + x]
                val a = if (y > 0) src[(y - 1) * w + x] else p
                val b = if (x < w - 1) src[y * w + x + 1] else p
                val c = if (x > 0) src[y * w + x - 1] else p
                val d = if (y < h - 1) src[(y + 1) * w + x] else p
                val o = 2 * y * ww + 2 * x
                dst[o] = if (c == a && c != d && a != b) a else p
                dst[o + 1] = if (a == b && a != c && b != d) b else p
                dst[o + ww] = if (d == c && d != b && c != a) c else p
                dst[o + ww + 1] = if (b == d && b != a && d != c) d else p
            }
        }
        return dst
    }
}
