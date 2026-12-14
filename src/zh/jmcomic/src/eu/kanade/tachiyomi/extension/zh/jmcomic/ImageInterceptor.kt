package eu.kanade.tachiyomi.extension.zh.jmcomic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * 18Comic 会把漫画图片在服务端纵向切片并倒序拼接，前端用 Canvas 反向还原。
 * 这里在 OkHttp 层拦截正文图片，解码后重绘再回写给阅读器。
 */
class ImageInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)

        if (!response.isSuccessful) return response

        // 只处理 /media/photos/{aid}/{name}.{ext}，封面(/media/albums/)与动图不受影响
        val match = PHOTO_URL_REGEX.find(request.url.toString()) ?: return response
        val aid = match.groupValues[1].toIntOrNull() ?: return response
        val imageName = match.groupValues[2]

        val sliceCount = sliceCount(aid, imageName)
        if (sliceCount <= 1) return response

        val body = response.body ?: return response
        val contentType = body.contentType()
        if (contentType?.subtype?.equals("gif", ignoreCase = true) == true) return response

        val sourceBytes = body.bytes()
        val source = BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size)
            ?: return withBody(response, sourceBytes, contentType)

        if (source.height < sliceCount) {
            source.recycle()
            return withBody(response, sourceBytes, contentType)
        }

        val descrambled = runCatching { descramble(source, sliceCount) }.getOrNull()
        source.recycle()
        if (descrambled == null) return withBody(response, sourceBytes, contentType)

        val output = ByteArrayOutputStream()
        descrambled.compress(Bitmap.CompressFormat.JPEG, 95, output)
        descrambled.recycle()

        return response.newBuilder()
            .removeHeader("Content-Length")
            .body(output.toByteArray().toResponseBody(JPEG_MEDIA_TYPE))
            .build()
    }

    private fun withBody(response: Response, bytes: ByteArray, contentType: MediaType?): Response =
        response.newBuilder()
            .body(bytes.toResponseBody(contentType))
            .build()

    /**
     * 切片数量：aid 越大切得越碎，>421926 的算法上限为 16 片。
     */
    private fun sliceCount(aid: Int, imageName: String): Int {
        if (aid < 220980) return 0
        if (aid < 268850) return 10
        val code = md5("$aid$imageName").last().code
        return if (aid < 421926) (code % 10) * 2 + 2 else (code % 8) * 2 + 2
    }

    private fun descramble(source: Bitmap, sliceCount: Int): Bitmap {
        val width = source.width
        val height = source.height
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        val sliceHeight = height / sliceCount
        val remainder = height % sliceCount

        for (i in 0 until sliceCount) {
            // 最底部那一片包含余数，被搬到顶部
            val srcY = height - sliceHeight * (i + 1) - remainder
            val dstY = if (i == 0) 0 else sliceHeight * i + remainder
            val heightOfSlice = if (i == 0) sliceHeight + remainder else sliceHeight

            canvas.drawBitmap(
                source,
                Rect(0, srcY, width, srcY + heightOfSlice),
                Rect(0, dstY, width, dstY + heightOfSlice),
                paint,
            )
        }
        return result
    }

    private fun md5(input: String): String = MessageDigest.getInstance("MD5")
        .digest(input.toByteArray())
        .joinToString("") { "%02x".format(it) }

    companion object {
        private val JPEG_MEDIA_TYPE = "image/jpeg".toMediaType()
        private val PHOTO_URL_REGEX = Regex(
            """/media/photos/(\d+)/([^/?#]+?)\.(?:jpe?g|webp|png)(?:[?#]|$)""",
            RegexOption.IGNORE_CASE,
        )
    }
}
