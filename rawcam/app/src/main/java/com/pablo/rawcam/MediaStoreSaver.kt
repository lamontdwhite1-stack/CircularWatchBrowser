package com.pablo.rawcam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.OutputStream

/** Saves into Pictures/RawCam through MediaStore (no storage permission on API 29+). */
object MediaStoreSaver {

    private const val RELATIVE_PATH = "Pictures/RawCam"

    fun saveJpeg(context: Context, bitmap: Bitmap, baseName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$baseName.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        return try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("No stream")
            out.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 97, it) }
            markReady(context, uri)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    /**
     * Saves camera JPEG bytes untouched. Full-res safety net: if a 50MP+
     * frame cannot be decoded/graded in memory, the original full-resolution
     * file still lands in the gallery instead of losing the shot.
     */
    fun saveJpegBytes(context: Context, bytes: ByteArray, baseName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$baseName.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        return try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("No stream")
            out.use { it.write(bytes) }
            markReady(context, uri)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    /**
     * Creates the DNG entry and hands back a stream for DngCreator to write into.
     * Caller must call [finishDng] (or delete the uri on failure).
     */
    fun createDngEntry(context: Context, baseName: String): Pair<Uri, OutputStream>? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$baseName.dng")
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        val stream = resolver.openOutputStream(uri)
        if (stream == null) {
            resolver.delete(uri, null, null)
            return null
        }
        return uri to stream
    }

    fun finishDng(context: Context, uri: Uri) = markReady(context, uri)

    fun discard(context: Context, uri: Uri) {
        try {
            context.contentResolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
    }

    private fun markReady(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, values, null, null)
        }
    }
}
