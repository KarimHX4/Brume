package fr.brume

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Shader
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Path
import android.graphics.Paint
import android.graphics.Point
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import kotlin.math.abs
import kotlin.math.max

/** Dessine le brouillard par-dessus la carte puis « gomme » les cellules dévoilées. */
class FogOverlay : Overlay() {
    // Texture de nuages, en deux couches d'échelles différentes fondues l'une dans l'autre :
    // elle grossit avec la carte au zoom, sans saut ni effet stroboscopique
    private val noise = makeNoise(256)
    private val mistA = Paint(Paint.FILTER_BITMAP_FLAG).apply { shader = BitmapShader(noise, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) }
    private val mistB = Paint(Paint.FILTER_BITMAP_FLAG).apply { shader = BitmapShader(noise, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) }
    private val mA = Matrix()
    private val mB = Matrix()
    private var anchor: GeoPoint? = null
    private val ap = Point()

    private fun layer(paint: Paint, m: Matrix, scale: Float, weight: Float, c: Canvas) {
        if (weight <= 0.02f) return
        val period = 256f * scale
        m.setScale(scale, scale)
        m.postTranslate(ap.x.toFloat() % period, ap.y.toFloat() % period)
        paint.shader.setLocalMatrix(m)
        paint.alpha = (weight * 255).toInt()
        c.drawPaint(paint)
    }
    private val clear = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    // Halo semi-transparent autour des zones dévoilées : bords de brume adoucis
    private val soft = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT); alpha = 70 }
    private val meFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF7CC4FF.toInt() }
    private val meStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 5f }
    private val accPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x307CC4FF }
    private val gp = GeoPoint(0.0, 0.0)
    private val p0 = Point()
    private val p1 = Point()
    private val rowDl = DoubleArray(Fog.CH)

    // Limites des communes
    private val bPath = Path()
    private var dens = 0f
    private val bShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x73000000; strokeJoin = Paint.Join.ROUND }
    private val bOther = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xD9FFFFFF.toInt(); strokeJoin = Paint.Join.ROUND }
    private val bFocus = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF7CC4FF.toInt(); strokeJoin = Paint.Join.ROUND }
    private val bGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x407CC4FF; strokeJoin = Paint.Join.ROUND }

    private fun setupPaints(d: Float) {
        if (d == dens) return
        dens = d
        bShadow.strokeWidth = 4f * d
        bOther.strokeWidth = 1.6f * d
        bOther.pathEffect = DashPathEffect(floatArrayOf(7f * d, 5f * d), 0f)
        bFocus.strokeWidth = 3f * d
        bGlow.strokeWidth = 9f * d
    }

    /** Construit le tracé des limites d'une commune en coordonnées écran (points trop proches sautés). */
    private fun buildBorder(c: City, pj: org.osmdroid.views.Projection): Boolean {
        bPath.reset()
        var any = false
        for (poly in c.polys) for (r in poly) {
            var lx = Int.MIN_VALUE; var ly = Int.MIN_VALUE
            var q = 0
            var first = true
            while (q + 1 < r.size) {
                gp.setCoords(r[q + 1], r[q]); pj.toPixels(gp, p0)
                if (first) { bPath.moveTo(p0.x.toFloat(), p0.y.toFloat()); first = false; lx = p0.x; ly = p0.y }
                else if (abs(p0.x - lx) + abs(p0.y - ly) >= 2) { bPath.lineTo(p0.x.toFloat(), p0.y.toFloat()); lx = p0.x; ly = p0.y }
                q += 2
            }
            if (!first) { bPath.close(); any = true }
        }
        return any
    }

    private fun drawBorders(c: Canvas, mv: MapView, pj: org.osmdroid.views.Projection) {
        setupPaints(mv.context.resources.displayMetrics.density)
        val bb = mv.boundingBox
        val m = Fog.me
        val list = synchronized(Fog.lock) { Fog.cities.values.toList() }
        val dlist = synchronized(Fog.lock) { Fog.districts.values.flatten() }
        val fid = Fog.focusId
        val focus = (if (fid != null) list.firstOrNull { it.id == fid } ?: dlist.firstOrNull { it.id == fid } else null)
            ?: if (m != null) list.firstOrNull { it.contains(m[0], m[1]) } else null
        // Seule la commune où l'on est (ou celle choisie dans « Mes villes ») est entourée, en bleu
        if (focus != null && buildBorder(focus, pj)) {
            c.drawPath(bPath, bGlow); c.drawPath(bPath, bShadow); c.drawPath(bPath, bFocus)
        }
    }

    override fun draw(c: Canvas, mv: MapView, shadow: Boolean) {
        if (shadow) return
        val pj = mv.projection
        val bb = mv.boundingBox
        val layer = c.saveLayer(null, null)
        val a = (Fog.fogAlpha.coerceIn(20, 100) * 255 / 100)
        c.drawColor((a shl 24) or 0x101626)
        // Texture accrochée à un point de la carte proche de l'écran
        var an = anchor
        if (an != null) pj.toPixels(an, ap)
        if (an == null || abs(ap.x) > 100_000 || abs(ap.y) > 100_000) {
            val ctr = mv.mapCenter
            an = GeoPoint(ctr.latitude, ctr.longitude); anchor = an
            pj.toPixels(an, ap)
        }
        val z = mv.zoomLevelDouble
        val f = (z - Math.floor(z)).toFloat()
        val s0 = (1.8 * Math.pow(2.0, f.toDouble())).toFloat()
        layer(mistA, mA, s0, f, c)            // petite échelle : apparaît en zoomant
        layer(mistB, mB, s0 * 2f, 1f - f, c)  // grande échelle : s'efface en zoomant
        drawRevealed(c, mv, pj, bb)
        c.restoreToCount(layer)
        if (Fog.showBorders) drawBorders(c, mv, pj)
    }

    // ---------- Zones dévoilées ----------
    // Chaque bloc de 64×64 cellules devient une petite image (1 pixel = 1 cellule) gardée en cache
    // et dessinée en une seule opération, étirée et lissée. Avant : un rectangle par cellule, soit
    // des centaines de milliers d'appels par image → app figée (ANR) avec beaucoup de zones explorées.
    private class Tile(val bmp: android.graphics.Bitmap, val hash: Int)
    private val tiles = object : LinkedHashMap<Long, Tile>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Tile>?): Boolean = size > 3000
    }
    private val pix = ByteArray(Fog.CH * Fog.CH)
    private val tileMatrix = Matrix()
    private val src = FloatArray(6)
    private val dst = FloatArray(6)
    private val reveal = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    // Vue très dézoomée : blocs minuscules regroupés dans un seul masque basse résolution
    private var coarse: android.graphics.Bitmap? = null
    private var coarseBuf = ByteArray(0)
    private val coarseRect = android.graphics.RectF()
    private val COARSE = 4

    private fun tileFor(k: Long, bits: ByteArray): android.graphics.Bitmap {
        val h = java.util.Arrays.hashCode(bits)
        val t = tiles[k]
        if (t != null && t.hash == h) return t.bmp
        java.util.Arrays.fill(pix, 0)
        Fog.forBits(bits) { li, lj -> pix[li * Fog.CH + lj] = 0xFF.toByte() }
        val bmp = t?.bmp ?: android.graphics.Bitmap.createBitmap(Fog.CH, Fog.CH, android.graphics.Bitmap.Config.ALPHA_8)
        bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(pix))
        tiles[k] = Tile(bmp, h)
        return bmp
    }

    private fun toScreen(lat: Double, lon: Double, pj: org.osmdroid.views.Projection, out: FloatArray, at: Int) {
        gp.setCoords(lat, lon); pj.toPixels(gp, p0)
        out[at] = p0.x.toFloat(); out[at + 1] = p0.y.toFloat()
    }

    private fun drawRevealed(c: Canvas, mv: MapView, pj: org.osmdroid.views.Projection, bb: org.osmdroid.util.BoundingBox) {
        val W = maxOf(1, mv.width); val H = maxOf(1, mv.height)
        val cw = W / COARSE + 1; val chh = H / COARSE + 1
        if (coarse == null || coarse!!.width != cw || coarse!!.height != chh) {
            coarse = android.graphics.Bitmap.createBitmap(cw, chh, android.graphics.Bitmap.Config.ALPHA_8)
            coarseBuf = ByteArray(coarse!!.rowBytes * chh)
        }
        val stride = coarse!!.rowBytes
        java.util.Arrays.fill(coarseBuf, 0)
        var anyCoarse = false
        val CH = Fog.CH
        src[0] = 0f; src[1] = 0f; src[2] = CH.toFloat(); src[3] = 0f; src[4] = 0f; src[5] = CH.toFloat()
        synchronized(Fog.lock) {
            for ((k, bits) in Fog.chunks) {
                val i0 = Fog.kci(k) * CH
                val cj = Fog.kcj(k)
                val lat0 = i0 * Fog.DLAT
                val lat1 = (i0 + CH) * Fog.DLAT
                if (lat1 < bb.latSouth || lat0 > bb.latNorth) continue
                val dl0 = Fog.dLon(i0)
                val dlTop = Fog.dLon(i0 + CH - 1)
                val lonA = cj * CH * minOf(dl0, dlTop)
                val lonB = (cj + 1) * CH * maxOf(dl0, dlTop)
                if (maxOf(lonA, lonB) < bb.lonWest || minOf(lonA, lonB) > bb.lonEast) continue
                // Coins du bloc à l'écran (chaque rangée a sa propre largeur en longitude)
                toScreen(lat0, cj * CH * dl0, pj, dst, 0)
                toScreen(lat0, (cj + 1) * CH * dl0, pj, dst, 2)
                toScreen(lat1, cj * CH * dlTop, pj, dst, 4)
                val wpx = abs(dst[2] - dst[0])
                if (wpx < 3f) {
                    // Bloc minuscule : un point dans le masque basse résolution
                    val x = ((dst[0] + dst[2]) / 2 / COARSE).toInt()
                    val y = ((dst[1] + dst[5]) / 2 / COARSE).toInt()
                    if (x in 0 until cw && y in 0 until chh) { coarseBuf[y * stride + x] = 0xFF.toByte(); anyCoarse = true }
                    continue
                }
                if (!tileMatrix.setPolyToPoly(src, 0, dst, 0, 3)) continue
                c.drawBitmap(tileFor(k, bits), tileMatrix, reveal)
            }
        }
        if (anyCoarse) {
            coarse!!.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(coarseBuf))
            coarseRect.set(0f, 0f, (cw * COARSE).toFloat(), (chh * COARSE).toFloat())
            c.drawBitmap(coarse!!, null, coarseRect, reveal)
        }
    }

    companion object {
        private fun smooth(t: Float) = t * t * (3 - 2 * t)

        /** Bruit de valeur multi-octaves, raccordable sur les bords (motif répétable sans couture). */
        fun makeNoise(size: Int): Bitmap {
            val rnd = java.util.Random(42)
            val acc = FloatArray(size * size)
            var amp = 1f
            var total = 0f
            for (cells in intArrayOf(3, 6, 12, 24, 48)) {
                val g = FloatArray(cells * cells) { rnd.nextFloat() }
                val step = size.toFloat() / cells
                for (y in 0 until size) {
                    val gy = y / step
                    val y0 = gy.toInt()
                    val fy = smooth(gy - y0)
                    val ya = (y0 % cells) * cells
                    val yb = ((y0 + 1) % cells) * cells
                    for (x in 0 until size) {
                        val gx = x / step
                        val x0 = gx.toInt()
                        val fx = smooth(gx - x0)
                        val xa = x0 % cells
                        val xb = (x0 + 1) % cells
                        val top = g[ya + xa] + (g[ya + xb] - g[ya + xa]) * fx
                        val bot = g[yb + xa] + (g[yb + xb] - g[yb + xa]) * fx
                        acc[y * size + x] += amp * (top + (bot - top) * fy)
                    }
                }
                total += amp
                amp *= 0.55f
            }
            val px = IntArray(size * size)
            for (i in px.indices) {
                val v = ((acc[i] / total - 0.38f) / 0.42f).coerceIn(0f, 1f)
                val a = (v * v * 75).toInt()
                px[i] = (a shl 24) or (0xBF shl 16) or (0xCC shl 8) or 0xE6
            }
            return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
        }
    }
}
