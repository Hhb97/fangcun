package com.example.npuchat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID

/** 聊天里的图片。待发送的放在缓存目录，发送后才移到永久目录。 */
class ImageStore(private val context: Context) {
    private val directory = File(context.filesDir, "images")
    private val cameraFile = File(context.cacheDir, "camera/photo.jpg")

    /** 相机把照片写到这里。 */
    fun cameraUri(): Uri {
        cameraFile.parentFile!!.mkdirs()
        cameraFile.delete()
        return FileProvider.getUriForFile(context, "${context.packageName}.files", cameraFile)
    }

    fun cameraPhoto(): Uri = Uri.fromFile(cameraFile)

    /** 按正确方向解码并缩小。模型只看低分辨率的图，保留原图没有意义。耗时操作，要放在后台线程。 */
    fun prepare(uri: Uri): File {
        val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > MAX_SIZE) {
                val scale = MAX_SIZE.toFloat() / longest
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1),
                )
            }
        }
        // JPEG 没有透明通道，透明部分垫成白色，否则会变黑
        val flat = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply {
            drawColor(Color.WHITE)
            drawBitmap(decoded, 0f, 0f, null)
        }
        val file = File(context.cacheDir, "draft-${UUID.randomUUID()}.jpg")
        file.outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        cameraFile.delete()
        return file
    }

    fun keep(draft: File): File {
        directory.mkdirs()
        val target = File(directory, draft.name.removePrefix("draft-"))
        return if (draft.renameTo(target)) target else draft.copyTo(target, overwrite = true).also { draft.delete() }
    }

    /** 上次没有发送的草稿。 */
    fun clearDrafts() {
        context.cacheDir.listFiles { file -> file.name.startsWith("draft-") }?.forEach { it.delete() }
    }

    private companion object {
        const val MAX_SIZE = 1024
    }
}
