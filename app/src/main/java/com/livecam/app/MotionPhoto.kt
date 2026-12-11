package com.livecam.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** JPEG + MP4 tertanam (format Motion Photo Google, setara Live Photo di Android). */
object MotionPhoto {

    fun build(jpeg: ByteArray, video: ByteArray, presentationUs: Long): ByteArray {
        require(jpeg.size > 4 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) { "Bukan JPEG" }

        val xmp = buildString {
            append("<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>")
            append("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Adobe XMP Core 5.1.0-jc003\">")
            append("<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">")
            append("<rdf:Description rdf:about=\"\" ")
            append("xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\" ")
            append("xmlns:Container=\"http://ns.google.com/photos/1.0/container/\" ")
            append("xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\" ")
            append("GCamera:MotionPhoto=\"1\" GCamera:MotionPhotoVersion=\"1\" ")
            append("GCamera:MotionPhotoPresentationTimestampUs=\"$presentationUs\" ")
            append("GCamera:MicroVideo=\"1\" GCamera:MicroVideoVersion=\"1\" ")
            append("GCamera:MicroVideoOffset=\"${video.size}\" ")
            append("GCamera:MicroVideoPresentationTimestampUs=\"$presentationUs\">")
            append("<Container:Directory><rdf:Seq>")
            append("<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"image/jpeg\" ")
            append("Item:Semantic=\"Primary\" Item:Length=\"0\" Item:Padding=\"0\"/></rdf:li>")
            append("<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"video/mp4\" ")
            append("Item:Semantic=\"MotionPhoto\" Item:Length=\"${video.size}\" Item:Padding=\"0\"/></rdf:li>")
            append("</rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>")
            append("<?xpacket end=\"w\"?>")
        }.toByteArray(Charsets.UTF_8)

        val header = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        val segLen = 2 + header.size + xmp.size
        require(segLen <= 0xFFFF) { "XMP terlalu besar" }

        // Sisipkan setelah deretan segmen APPn di awal file (EXIF dsb).
        var pos = 2
        while (pos + 4 <= jpeg.size &&
            jpeg[pos] == 0xFF.toByte() &&
            (jpeg[pos + 1].toInt() and 0xF0) == 0xE0
        ) {
            val len = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            pos += 2 + len
        }
        if (pos > jpeg.size) pos = 2

        val out = ByteArrayOutputStream(jpeg.size + video.size + segLen + 4)
        out.write(jpeg, 0, pos)
        out.write(0xFF)
        out.write(0xE1)
        out.write((segLen shr 8) and 0xFF)
        out.write(segLen and 0xFF)
        out.write(header)
        out.write(xmp)
        out.write(jpeg, pos, jpeg.size - pos)
        out.write(video)
        return out.toByteArray()
    }
}

object MediaSaver {

    fun save(context: Context, jpeg: ByteArray, mp4: File, stillUs: Long, baseName: String) {
        val video = mp4.readBytes()
        val motion = MotionPhoto.build(jpeg, video, stillUs)
        val now = System.currentTimeMillis()

        write(
            context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "$baseName.jpg", "image/jpeg",
            Environment.DIRECTORY_PICTURES + "/LiveCam", now
        ) { it.write(motion) }

        write(
            context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            "$baseName.mp4", "video/mp4",
            Environment.DIRECTORY_MOVIES + "/LiveCam", now
        ) { it.write(video) }
    }

    private fun write(
        context: Context,
        collection: Uri,
        name: String,
        mime: String,
        relativePath: String,
        takenMs: Long,
        body: (OutputStream) -> Unit
    ) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.DATE_TAKEN, takenMs)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Gagal membuat entri MediaStore untuk $name")
        try {
            val stream = resolver.openOutputStream(uri)
                ?: throw IOException("Gagal membuka output untuk $name")
            stream.use { body(it) }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }
}
