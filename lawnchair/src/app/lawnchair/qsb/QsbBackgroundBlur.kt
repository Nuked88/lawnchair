package app.lawnchair.qsb

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.View
import app.lawnchair.wallpaper.BlurredWallpaperProvider
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.systemui.shared.system.BlurUtils

/**
 * Frosted glass background for [view], blurring the wallpaper behind the launcher window.
 *
 * Two backends, because the compositor only cooperates on some devices:
 * - AOSP cross-window blur, via `ViewRootImpl.createBackgroundBlurDrawable`. The framework tracks
 *   the view position, so the blur follows layout and animations on its own, and it works with any
 *   wallpaper, live ones included.
 * - A blurred copy of the wallpaper drawn by us ([BlurredWallpaperProvider]), for devices that
 *   refuse the first one. One UI is the notable case: it leaves
 *   `ro.surface_flinger.supports_background_blur` unset, and its own `View.semSetBlurInfo` only
 *   registers a region SurfaceFlinger tints but never fills with blurred wallpaper.
 *
 * The launcher surface is blurred as a whole in All Apps/Overview (see `BaseDepthController`), so
 * on the AOSP backend the region has to be hidden there via [setVisible] to avoid blurring an
 * already blurred backdrop.
 */
class QsbBackgroundBlur(private val view: View) {

    private var drawable: BackgroundBlurDrawable? = null
    private var wallpaperDrawable: WallpaperBlurDrawable? = null
    private var visible = true
    private var radiusPx = 0
    private var cornerRadiusPx = 0f

    private val wallpaperListener = { applyWallpaper(if (visible) radiusPx else 0) }

    /**
     * @param radiusPx blur radius in pixels; `0` disables the effect.
     * @param cornerRadiusPx corner radius of the blurred region, matching the drawn background.
     */
    fun update(radiusPx: Int, cornerRadiusPx: Float) {
        this.radiusPx = radiusPx
        this.cornerRadiusPx = cornerRadiusPx
        apply()
    }

    fun setVisible(visible: Boolean) {
        if (this.visible == visible) return
        this.visible = visible
        apply()
    }

    fun clear() {
        radiusPx = 0
        apply()
    }

    private fun apply() {
        val radius = if (visible) radiusPx else 0
        if (BlurUtils.supportsBlursOnWindows()) {
            applyAosp(radius)
        } else {
            // One UI registers a semSetBlurInfo region SurfaceFlinger tints but never fills with
            // blurred wallpaper, so there is no OEM path worth taking here.
            applyWallpaper(radius)
        }
    }

    // ComposeView is a ViewGroup, and those skip drawing their own background unless told not to,
    // which is why both backends call setWillNotDraw(false) after attaching their drawable.
    private fun applyAosp(radius: Int) {
        if (radius <= 0) {
            if (drawable == null) return
            drawable = null
            view.background = null
            return
        }
        val blurDrawable = drawable ?: create() ?: return
        blurDrawable.setBlurRadius(radius)
        blurDrawable.setCornerRadius(cornerRadiusPx)
        view.invalidate()
    }

    private fun create(): BackgroundBlurDrawable? {
        // Requires an attached window; callers retry once the view is attached.
        val viewRoot = view.viewRootImpl ?: return null
        return try {
            viewRoot.createBackgroundBlurDrawable().also {
                drawable = it
                view.background = it
                view.setWillNotDraw(false)
            }
        } catch (t: Throwable) {
            // ponytail: hidden API, a ROM without it falls back to the wallpaper copy anyway.
            Log.w(TAG, "background blur unavailable", t)
            null
        }
    }

    private fun applyWallpaper(radius: Int) {
        val provider = BlurredWallpaperProvider.INSTANCE.get(view.context)
        if (radius <= 0) {
            provider.removeListener(wallpaperListener)
            if (wallpaperDrawable == null) return
            wallpaperDrawable = null
            view.background = null
            return
        }
        provider.addListener(wallpaperListener)
        provider.request(radius)
        val bitmap = provider.bitmap ?: return
        val blurDrawable = wallpaperDrawable?.takeIf { it.bitmap == bitmap }
            ?: WallpaperBlurDrawable(view, bitmap).also {
                wallpaperDrawable = it
                view.background = it
                view.setWillNotDraw(false)
            }
        blurDrawable.cornerRadius = cornerRadiusPx
        view.invalidate()
    }

    /**
     * Draws the part of the pre-blurred wallpaper that sits behind [view], so the view looks like a
     * window onto the blurred wallpaper. The bitmap covers the whole screen, hence the shader
     * offset by the view's position on screen.
     */
    private class WallpaperBlurDrawable(
        private val view: View,
        val bitmap: Bitmap,
    ) : Drawable() {

        var cornerRadius = 0f

        private val bitmapShader =
            BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = bitmapShader }
        private val matrix = Matrix()
        private val location = IntArray(2)
        private val rect = RectF()

        override fun draw(canvas: Canvas) {
            val metrics = view.resources.displayMetrics
            view.getLocationOnScreen(location)
            matrix.setScale(
                metrics.widthPixels.toFloat() / bitmap.width,
                metrics.heightPixels.toFloat() / bitmap.height,
            )
            matrix.postTranslate(-location[0].toFloat(), -location[1].toFloat())
            bitmapShader.setLocalMatrix(matrix)

            rect.set(bounds)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Drawable")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val TAG = "QsbBackgroundBlur"

        /**
         * Whether this device can show the effect at all: either the compositor blurs behind the
         * launcher window, or the wallpaper can be read and blurred by us.
         */
        fun isSupported(context: Context): Boolean = BlurUtils.supportsBlursOnWindows() || BlurredWallpaperProvider.isReadable(context)
    }
}
