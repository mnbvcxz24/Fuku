package com.moldyhub.fuku

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

object CloneIconProcessor {
    private const val ICON_SIZE = 1024
    // Android's adaptive icon foreground safe zone is approximately 2/3 of its canvas.
    private const val SAFE_AREA_SCALE = 0.66f

    fun importIcon(context: Context, uri: Uri): File {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = context.contentResolver.openInputStream(uri)
            ?: error("Could not open the selected image.")
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "The selected file is not a supported image." }

        var sampleSize = 1
        while (max(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize) > 2048) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: error("Could not decode the selected image.")

        // Preserve the complete imported image. Fit it into a square rather than
        // center-cropping it, which used to cut off artwork near the edges.
        val square = fitToSquare(decoded, ICON_SIZE)
        if (square !== decoded) decoded.recycle()
        val scaled = square

        val output = File(context.cacheDir, "fuku_clone_custom_icon.${iconFileExtension()}")
        FileOutputStream(output).use {
            check(compressWebp(scaled, it)) {
                "Could not save the selected icon image."
            }
            it.fd.sync()
        }
        scaled.recycle()
        return output
    }

    fun previewBitmap(context: Context, customIconPath: String?, hueDegrees: Float): Bitmap {
        val loaded = if (customIconPath.isNullOrBlank()) {
            BitmapFactory.decodeResource(context.resources, R.drawable.fuku_clone_default_icon)
        } else {
            BitmapFactory.decodeFile(File(customIconPath).absolutePath)
        } ?: error("Could not load the selected clone icon.")
        // Android launcher icons are masked. Keep artwork inside the adaptive-icon
        // safe area so launchers do not crop or visually zoom the logo.
        val safe = fitToSafeSquare(loaded, ICON_SIZE, SAFE_AREA_SCALE)
        loaded.recycle()
        val adjusted = applyHue(safe, hueDegrees.coerceIn(0f, 360f))
        safe.recycle()

        // Keep the complete opaque artwork for both the preview and generated clone icons.
        return adjusted
    }

    fun createDensityIconBytes(context: Context, customIconFile: File?, hueDegrees: Float): Map<String, ByteArray> {
        val source = previewBitmap(context, customIconFile?.absolutePath, hueDegrees)
        return try {
            listOf(
                "mdpi" to 48,
                "hdpi" to 72,
                "xhdpi" to 96,
                "xxhdpi" to 144,
                "xxxhdpi" to 192,
                "nodpi" to 192
            ).associate { (density, size) ->
                val scaled = Bitmap.createScaledBitmap(source, size, size, true)
                try {
                    val output = ByteArrayOutputStream()
                    check(compressWebp(scaled, output)) { "Could not encode the $density clone icon." }
                    density to output.toByteArray()
                } finally {
                    if (scaled !== source) scaled.recycle()
                }
            }
        } finally {
            source.recycle()
        }
    }

    fun createAdaptiveForegroundBytesByDensity(context: Context, customIconFile: File?, hueDegrees: Float): Map<String, ByteArray> {
        val source = previewBitmap(context, customIconFile?.absolutePath, hueDegrees)
        return try {
            listOf(
                "mdpi" to 108,
                "hdpi" to 162,
                "xhdpi" to 216,
                "xxhdpi" to 324,
                "xxxhdpi" to 432,
                "nodpi" to 432
            ).associate { (density, size) ->
                val foreground = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(foreground)
                    val destination = RectF(0f, 0f, size.toFloat(), size.toFloat())
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
                    canvas.drawBitmap(source, null, destination, paint)
                    val output = ByteArrayOutputStream()
                    check(compressWebp(foreground, output)) {
                        "Could not encode the $density adaptive clone icon."
                    }
                    density to output.toByteArray()
                } finally {
                    foreground.recycle()
                }
            }
        } finally {
            source.recycle()
        }
    }

    fun createWebpBytes(context: Context, customIconFile: File?, hueDegrees: Float): ByteArray {
        val bitmap = previewBitmap(context, customIconFile?.absolutePath, hueDegrees)
        return try {
            ByteArrayOutputStream().use { output ->
                check(compressWebp(bitmap, output)) {
                    "Could not encode the clone icon."
                }
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun iconFileExtension(): String =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) "webp" else "png"

    private fun compressWebp(bitmap: Bitmap, output: java.io.OutputStream): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, output)
        } else {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        }
    }

    private fun fitToSquare(source: Bitmap, size: Int): Bitmap {
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val scale = min(size.toFloat() / source.width, size.toFloat() / source.height)
        val width = source.width * scale
        val height = source.height * scale
        val left = (size - width) / 2f
        val top = (size - height) / 2f
        Canvas(output).drawBitmap(
            source,
            null,
            RectF(left, top, left + width, top + height),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        )
        return output
    }

    private fun fitToSafeSquare(source: Bitmap, size: Int, contentScale: Float): Bitmap {
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val maxContentSize = size * contentScale
        val scale = min(maxContentSize / source.width, maxContentSize / source.height)
        val width = source.width * scale
        val height = source.height * scale
        val left = (size - width) / 2f
        val top = (size - height) / 2f
        Canvas(output).drawBitmap(
            source,
            null,
            RectF(left, top, left + width, top + height),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        )
        return output
    }

    private fun applyHue(source: Bitmap, degrees: Float): Bitmap {
        // Rotate hue in HSV space so saturation, brightness, and alpha remain intact.
        // This avoids the channel mixing and color shifts of an RGB color-matrix rotation.
        val pixels = IntArray(source.width * source.height)
        source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        val hsv = FloatArray(3)
        for (index in pixels.indices) {
            val color = pixels[index]
            if ((color ushr 24) == 0) continue
            android.graphics.Color.colorToHSV(color, hsv)
            hsv[0] = (hsv[0] + degrees) % 360f
            pixels[index] = android.graphics.Color.HSVToColor(android.graphics.Color.alpha(color), hsv)
        }
        return Bitmap.createBitmap(pixels, source.width, source.height, Bitmap.Config.ARGB_8888)
    }
}
