package net.sisyphos.app.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reads a picked file (A14): photos are decoded (which applies the EXIF rotation), scaled so the long edge is at
 * most 2048 px and re-encoded as JPEG q85, which drops the EXIF block; other files are sent as they are.
 */
class AttachmentPreparer(private val context: Context) {
    suspend fun prepare(uriString: String): PreparedFile = withContext(Dispatchers.IO) {
        val uri = Uri.parse(uriString)
        val resolver = context.contentResolver
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val name = displayName(uri) ?: "dosya"
        if (mime.startsWith("image/")) {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longEdge = maxOf(info.size.width, info.size.height)
                if (longEdge > MAX_EDGE) {
                    val scale = MAX_EDGE.toFloat() / longEdge
                    decoder.setTargetSize(
                        (info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            bitmap.recycle()
            PreparedFile(out.toByteArray(), name.substringBeforeLast('.') + ".jpg", "image/jpeg")
        } else {
            val bytes = resolver.openInputStream(uri)?.use { input ->
                val data = input.readNBytes(MAX_FILE_BYTES + 1)
                require(data.size <= MAX_FILE_BYTES) { "file too large" }
                data
            } ?: error("cannot open $uriString")
            PreparedFile(bytes, name, mime)
        }
    }

    private fun displayName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private companion object {
        const val MAX_EDGE = 2048
        const val JPEG_QUALITY = 85
        const val MAX_FILE_BYTES = 20 * 1024 * 1024 // the gateway's upload limit (spec §5.2.2)
    }
}
