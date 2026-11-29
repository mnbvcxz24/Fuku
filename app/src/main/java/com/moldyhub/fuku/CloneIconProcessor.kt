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

        val square = centerCrop(decoded)
        if (square !== decoded) decoded.recycle()
        val scaled = Bitmap.createScaledBitmap(square, ICON_SIZE, ICON_SIZE, true)
        if (scaled !== square) square.recycle()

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
        val square = centerCrop(loaded)
        if (square !== loaded) loaded.recycle()

        // Keep the complete selected icon artwork and apply hue first.
        val scaled = Bitmap.createScaledBitmap(square, ICON_SIZE, ICON_SIZE, true)
        if (scaled !== square) square.recycle()
        val adjusted = applyHue(scaled, hueDegrees.coerceIn(0f, 360f))
        scaled.recycle()

        // For the built-in icon only, make its blue outline/background transparent
        // after hue adjustment. The target hue follows the same hue rotation, so
        // green/white logo artwork is preserved instead of removing all saturated pixels.
        if (customIconPath.isNullOrBlank()) {
            val transparent = removeBlueBackground(adjusted, hueDegrees.coerceIn(0f, 360f))
            adjusted.recycle()
            return transparent
        }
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
                    val inset = size * 0.17f
                    val destination = RectF(inset, inset, size - inset, size - inset)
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

    private fun removeBlueBackground(source: Bitmap, hueRotation: Float): Bitmap {
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)

        val targetHue = (220f + hueRotation) % 360f
        val hsv = FloatArray(3)
        val visited = BooleanArray(pixels.size)
        val queue = java.util.ArrayDeque<Int>()

        fun isBlueBackground(index: Int): Boolean {
            val color = pixels[index]
            // The artwork has a transparent margin, so the fill has to pass
            // through it to reach the blue tile inside.
            if ((color ushr 24) == 0) return true
            android.graphics.Color.colorToHSV(color, hsv)
            val hueDistance = kotlin.math.abs(((hsv[0] - targetHue + 540f) % 360f) - 180f)
            // Allow antialiased blue edge pixels, but require a blue hue and
            // meaningful saturation so neutral/white logo details are retained.
            return hueDistance <= 45f && hsv[1] >= 0.35f && hsv[2] >= 0.12f
        }

        // Seed only blue pixels touching the image perimeter. Flood-fill then
        // removes the connected blue rim/background without erasing blue details
        // elsewhere in the logo or green/yellow portions of the artwork.
        for (x in 0 until width) {
            val top = x
            val bottom = (height - 1) * width + x
            if (isBlueBackground(top)) { visited[top] = true; queue.add(top) }
            if (isBlueBackground(bottom) && !visited[bottom]) { visited[bottom] = true; queue.add(bottom) }
        }
        for (y in 0 until height) {
            val left = y * width
            val right = y * width + width - 1
            if (isBlueBackground(left) && !visited[left]) { visited[left] = true; queue.add(left) }
            if (isBlueBackground(right) && !visited[right]) { visited[right] = true; queue.add(right) }
        }

        while (queue.isNotEmpty()) {
            val index = queue.removeFirst()
            pixels[index] = pixels[index] and 0x00FFFFFF
            val x = index % width
            val y = index / width
            for (dy in -1..1) {
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val next = ny * width + nx
                    if (!visited[next] && isBlueBackground(next)) {
                        visited[next] = true
                        queue.add(next)
                    }
                }
            }
        }

        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun centerCrop(source: Bitmap): Bitmap {
        val side = min(source.width, source.height)
        val left = (source.width - side) / 2
        val top = (source.height - side) / 2
        return Bitmap.createBitmap(source, left, top, side, side)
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
