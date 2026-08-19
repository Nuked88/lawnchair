package app.lawnchair.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import app.lawnchair.launcherNullable
import app.lawnchair.preferences.PreferenceManager
import app.lawnchair.wallpaper.BlurredWallpaperProvider
import com.android.launcher3.LauncherState
import com.android.launcher3.R
import com.android.launcher3.Utilities
import com.android.launcher3.statemanager.StateManager
import com.android.launcher3.util.SystemUiController
import com.android.launcher3.util.Themes
import com.android.launcher3.views.ScrimView

class LawnchairScrimView(context: Context, attrs: AttributeSet?) : ScrimView(context, attrs) {

    private companion object {
        /** All Apps progress this close to an end counts as settled there. */
        const val SETTLED = 0.01f
    }

    private var drawerOpacity = 0f

    private var blurRadiusPx = 0
    private val blurProvider = BlurredWallpaperProvider.INSTANCE.get(context)
    private val blurListener = { invalidate() }
    private val blurPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val blurRect = RectF()
    private val location = IntArray(2)

    init {
        val pm = PreferenceManager.getInstance(context)
        pm.drawerOpacity.subscribeValues(this) {
            drawerOpacity = it
        }
        pm.drawerBlur.subscribeValues(this) {
            setBlurRadius(Utilities.dpToPx(it.toFloat(), context))
        }
    }

    /** The scrim is not redrawn once a transition settles, so the last frame has to be forced. */
    private val stateListener = object : StateManager.StateListener<LauncherState> {
        override fun onStateTransitionStart(toState: LauncherState) = invalidate()
        override fun onStateTransitionComplete(finalState: LauncherState) = invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.launcherNullable?.stateManager?.addStateListener(stateListener)
    }

    private fun setBlurRadius(radiusPx: Int) {
        blurRadiusPx = radiusPx
        if (radiusPx > 0) {
            blurProvider.addListener(blurListener)
            blurProvider.request(radiusPx)
        } else {
            blurProvider.removeListener(blurListener)
            super.setBackgroundColor(mBackgroundColor)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (blurRadiusPx > 0) {
            // All Apps progress is 1 when closed and 0 when open. The scrim colour cannot drive
            // this: with the blur flag on it stays nearly transparent. Snapped at the ends, since
            // a progress that settles just short of 1 would leave a permanent haze on the
            // workspace and keep re-invalidating forever.
            val progress = context.launcherNullable?.allAppsController?.progress ?: 1f
            val open = (1f - progress).coerceIn(0f, 1f).let { if (it < SETTLED) 0f else it }
            val bitmap = blurProvider.bitmap
            if (bitmap != null && open > 0f) {
                // Drawn opaque, otherwise the sharp wallpaper behind the window shows through it.
                blurPaint.alpha = (open * 255f).toInt()
                // Mapped to the screen rather than stretched over this view: the scrim starts
                // below the status bar, and stretching would slide the wallpaper out of place.
                val metrics = resources.displayMetrics
                getLocationOnScreen(location)
                blurRect.set(
                    -location[0].toFloat(),
                    -location[1].toFloat(),
                    metrics.widthPixels - location[0].toFloat(),
                    metrics.heightPixels - location[1].toFloat(),
                )
                canvas.drawBitmap(bitmap, null, blurRect, blurPaint)

                if (open < 1f - SETTLED) {
                    // Nothing else redraws the scrim while All Apps slides, so stale pixels would
                    // otherwise stay on screen for the whole transition.
                    postInvalidateOnAnimation()
                }
            }
        }
        super.onDraw(canvas)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        context.launcherNullable?.stateManager?.removeStateListener(stateListener)
        blurProvider.removeListener(blurListener)
    }

    override fun updateSysUiColors() {
        val threshold = STATUS_BAR_COLOR_FORCE_UPDATE_THRESHOLD
        val forceChange = visibility == VISIBLE &&
            alpha > threshold &&
            Color.alpha(mBackgroundColor) / (255f * drawerOpacity) > threshold
        with(systemUiController) {
            if (forceChange) {
                updateUiState(SystemUiController.UI_STATE_SCRIM_VIEW, !isScrimDark)
            } else {
                updateUiState(SystemUiController.UI_STATE_SCRIM_VIEW, 0)
            }
        }
    }

    override fun isScrimDark() = if (drawerOpacity <= 0.3f) {
        !Themes.getAttrBoolean(context, R.attr.isWorkspaceDarkText)
    } else {
        super.isScrimDark()
    }
}
