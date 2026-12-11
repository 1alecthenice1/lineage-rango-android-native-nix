package lineage.rango.iconpreview

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.Bundle
import android.widget.ImageView
import com.android.launcher3.icons.MonochromeIconFactory
import com.android.launcher3.icons.mono.PigmentDab

/** The phone's launcher apps as pigment-dab icons over the wallpaper still, drawn with the real
 *  iconloaderlib code (MonochromeIconFactory for apps without a monochrome layer, PigmentDab). */
class PreviewActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val bg = assets.open("sky.png").use { BitmapFactory.decodeStream(it) }.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(bg)
        val apps = packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
        val cols = 5; val cell = bg.width / cols; val icon = (cell * 0.62f).toInt()
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2EDE0.toInt(); textSize = cell * 0.13f; textAlign = Paint.Align.CENTER; setShadowLayer(4f, 0f, 1f, 0x99000000.toInt()) }
        val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { colorFilter = PorterDuffColorFilter(PigmentDab.GLYPH, PorterDuff.Mode.SRC_IN) }
        val top = (bg.height * 0.12f).toInt()
        apps.take(cols * 9).forEachIndexed { i, ri ->
            val x = (i % cols) * cell + (cell - icon) / 2; val y = top + (i / cols) * (cell * 1.25f).toInt()
            val r = Rect(x, y, x + icon, y + icon)
            val pkg = ri.activityInfo.packageName
            val color = PigmentDab.colorFor(pkg)
            PigmentDab.draw(c, r, color, PigmentDab.variantFor(color), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            val gi = (icon * PigmentDab.GLYPH_INSET).toInt()      // same inset as ThemedIconDelegate
            c.drawBitmap(mono(ri.loadIcon(packageManager), icon), null, Rect(r.left + gi, r.top + gi, r.right - gi, r.bottom - gi), glyphPaint)
            var name = ri.loadLabel(packageManager).toString(); if (name.length > 11) name = name.take(10) + "…"
            c.drawText(name, (x + icon / 2).toFloat(), y + icon + cell * 0.17f, label)
        }
        setContentView(ImageView(this).apply { setImageBitmap(bg); scaleType = ImageView.ScaleType.FIT_XY })
    }

    /** like MonoIconThemeController.createThemedBitmap: the app's monochrome layer, else generated */
    private fun mono(d: Drawable, size: Int): Bitmap {
        val adaptive = d as? AdaptiveIconDrawable
            ?: AdaptiveIconDrawable(ColorDrawable(Color.WHITE), InsetDrawable(d, 0.2f))
        val m = adaptive.monochrome
        val dr = if (m != null) InsetDrawable(m, -AdaptiveIconDrawable.getExtraInsetFraction())
                 else MonochromeIconFactory(size).wrap(adaptive)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
        dr.setBounds(0, 0, size, size); dr.draw(Canvas(out))
        return out
    }
}
