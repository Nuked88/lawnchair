package app.lawnchair.wallpaper

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.util.Log
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import app.lawnchair.util.FileAccessManager
import app.lawnchair.util.FileAccessState
import com.android.launcher3.util.Executors
import com.android.launcher3.util.MainThreadInitializedObject
import com.android.launcher3.util.SafeCloseable

/**
 * Blurs the current wallpaper into a bitmap the launcher can draw itself.
 *
 * This is the fallback for devices without AOSP cross-window blur, where the compositor refuses to
 * blur what is behind the launcher window (notably One UI). Reading the wallpaper needs "all files"
 * access and only works for static wallpapers, so both are checked before anything is loaded.
 */
class BlurredWallpaperProvider private constructor(private val context: Context) : SafeCloseable {

    private val listeners = mutableSetOf<() -> Unit>()
    private var loadedRadius = -1
    private var loading = false

    /** A new wallpaper means the cached blur is stale; colours change whenever it does. */
    private val wallpaperChangeListener = object : WallpaperManagerCompat.OnColorsChangedListener {
        override fun onColorsChanged() {
            val radius = loadedRadius
            invalidate()
            if (radius > 0) request(radius)
        }
    }

    init {
        WallpaperManagerCompat.INSTANCE.get(context).addOnChangeListener(wallpaperChangeListener)
    }

    /** The blurred wallpaper, or `null` until [request] has produced one. */
    var bitmap: Bitmap? = null
        private set

    /**
     * Asks for the wallpaper blurred at [radiusPx], loading it off the main thread when needed.
     * Listeners are notified once a new bitmap is ready.
     */
    fun request(radiusPx: Int) {
        if (radiusPx <= 0) {
            bitmap = null
            loadedRadius = -1
            return
        }
        if (radiusPx == loadedRadius || loading) return
        loading = true
        Executors.THREAD_POOL_EXECUTOR.execute {
            val blurred = load(radiusPx)
            Executors.MAIN_EXECUTOR.execute {
                loading = false
                if (blurred != null) {
                    bitmap = blurred
                    loadedRadius = radiusPx
                    listeners.toList().forEach { it() }
                }
            }
        }
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    /** Drops the cached bitmap, so the next [request] reloads it (e.g. after a wallpaper change). */
    fun invalidate() {
        bitmap = null
        loadedRadius = -1
    }

    override fun close() {
        WallpaperManagerCompat.INSTANCE.get(context).removeOnChangeListener(wallpaperChangeListener)
        listeners.clear()
        bitmap = null
    }

    @SuppressLint("MissingPermission")
    private fun load(radiusPx: Int): Bitmap? {
        if (!isReadable(context)) return null
        val wallpaper = currentWallpaper() ?: return null

        val metrics = context.resources.displayMetrics
        val width = (metrics.widthPixels / DOWNSCALE).coerceAtLeast(1)
        val height = (metrics.heightPixels / DOWNSCALE).coerceAtLeast(1)

        // ponytail: stretched to the screen rather than matched to the wallpaper's own crop and
        // parallax offset. Off by a few pixels while swiping pages, invisible once blurred.
        val source = createBitmap(width, height)
        wallpaper.setBounds(0, 0, width, height)
        wallpaper.draw(Canvas(source))

        return blur(source, radiusPx.toFloat() / DOWNSCALE).also { source.recycle() }
    }

    /**
     * The wallpaper image, whichever way this device exposes it. Samsung wraps even plain photos in
     * a "layered" wallpaper service, so the wallpaper file is tried before giving up on the
     * [WallpaperManager.getWallpaperInfo] check that would call it a live wallpaper.
     */
    @SuppressLint("MissingPermission")
    private fun currentWallpaper(): Drawable? {
        val manager = WallpaperManager.getInstance(context)
        runCatching {
            manager.getWallpaperFile(WallpaperManager.FLAG_SYSTEM)?.use { file ->
                BitmapFactory.decodeFileDescriptor(file.fileDescriptor)
                    ?.toDrawable(context.resources)
            }
        }.onFailure { Log.w(TAG, "cannot read wallpaper file", it) }
            .getOrNull()
            ?.let { return it }

        return runCatching { manager.drawable }
            .onFailure { Log.w(TAG, "cannot read wallpaper", it) }
            .getOrNull()
    }

    /** Renders [source] through a blur [RenderEffect] and reads the result back as a bitmap. */
    private fun blur(source: Bitmap, radius: Float): Bitmap? {
        if (radius <= 0f) return source.copy(Bitmap.Config.ARGB_8888, false)
        var reader: ImageReader? = null
        var renderer: android.graphics.HardwareRenderer? = null
        return try {
            reader = ImageReader.newInstance(
                source.width,
                source.height,
                PixelFormat.RGBA_8888,
                1,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
            )
            val node = RenderNode("BlurredWallpaper").apply {
                setPosition(0, 0, source.width, source.height)
                setRenderEffect(
                    RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP),
                )
            }
            node.beginRecording().drawBitmap(source, 0f, 0f, null)
            node.endRecording()

            renderer = android.graphics.HardwareRenderer().apply {
                setSurface(reader.surface)
                setContentRoot(node)
            }
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()

            val image = reader.acquireNextImage() ?: return null
            val buffer = image.hardwareBuffer
            val result = buffer?.let {
                Bitmap.wrapHardwareBuffer(it, ColorSpace.get(ColorSpace.Named.SRGB))
                    ?.copy(Bitmap.Config.ARGB_8888, false)
            }
            buffer?.close()
            image.close()
            result
        } catch (t: Throwable) {
            Log.w(TAG, "cannot blur wallpaper", t)
            null
        } finally {
            renderer?.destroy()
            reader?.close()
        }
    }

    companion object {
        private const val TAG = "BlurredWallpaperProvider"

        /** The wallpaper is blurred anyway, so a quarter of the resolution is plenty. */
        private const val DOWNSCALE = 4

        @JvmField
        val INSTANCE = MainThreadInitializedObject(::BlurredWallpaperProvider)

        /**
         * Whether reading the wallpaper is worth attempting: it needs the file access permission on
         * Android 13+. Whether pixels actually come back is decided by [currentWallpaper], since a
         * live wallpaper component does not always mean there is no image behind it.
         */
        @JvmStatic
        fun isReadable(context: Context): Boolean = FileAccessManager.INSTANCE.get(context).wallpaperAccessState.value !=
            FileAccessState.Denied
    }
}
