package com.classic.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.media.Image
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val XYZ_D50_TO_SRGB = floatArrayOf(
    3.1339f, -1.6170f, -0.4906f,
    -0.9785f, 1.9160f, 0.0334f,
    0.0720f, -0.2290f, 1.4046f
)

fun parseColorMatrix(s: String): FloatArray {
    val out = FloatArray(9)
    val regex = Regex("(-?\\d+)/(\\d+)")
    val matches = regex.findAll(s).toList()
    for (i in 0 until minOf(9, matches.size)) {
        val n = matches[i].groupValues[1].toFloat()
        val d = matches[i].groupValues[2].toFloat()
        out[i] = if (d != 0f) n / d else 0f
    }
    return out
}

fun parseBlackLevel(s: String): FloatArray {
    val nums = Regex("(-?\\d+)").findAll(s).map { it.value.toFloat() }.toList()
    val r = nums.getOrNull(0) ?: 0f
    val g1 = nums.getOrNull(1) ?: r
    val g2 = nums.getOrNull(2) ?: g1
    val b = nums.getOrNull(3) ?: g2
    return floatArrayOf(r, (g1 + g2) * 0.5f, b)
}

fun mergeForwardMatrixToSRGB(forward: FloatArray): FloatArray {
    if (forward.size < 9) return floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    )
    val merged = FloatArray(9)
    for (row in 0 until 3) {
        for (col in 0 until 3) {
            var sum = 0f
            for (k in 0 until 3) {
                sum += XYZ_D50_TO_SRGB[row * 3 + k] * forward[k * 3 + col]
            }
            merged[row * 3 + col] = sum
        }
    }
    return floatArrayOf(
        merged[0], merged[3], merged[6],
        merged[1], merged[4], merged[7],
        merged[2], merged[5], merged[8]
    )
}

fun extractRawShorts(image: Image): ShortArray {
    val plane = image.planes[0]
    val buffer = plane.buffer
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val width = image.width
    val height = image.height
    val raw = ShortArray(width * height)
    if (rowStride == width * 2 && pixelStride == 2) {
        buffer.asShortBuffer().get(raw)
        return raw
    }
    val shortBuffer = buffer.asShortBuffer()
    var idx = 0
    for (row in 0 until height) {
        for (col in 0 until width) {
            val pos = row * (rowStride / 2) + col * (pixelStride / 2)
            raw[idx++] = shortBuffer.get(pos)
        }
    }
    return raw
}

fun logMiddleShorts(tag: String, data: ShortArray, w: Int, h: Int) {
    if (data.size < w * h) return
    val center = (h / 2) * w + (w / 2)
    val start = (center - 5).coerceAtLeast(0)
    val end = (center + 5).coerceAtMost(data.size)
    val vals = (start until end).map { data[it].toInt() and 0xFFFF }
    Log.d(tag, "middle10 shorts idx[$start..${end-1}]: ${vals.joinToString(",")}")
}

fun logMiddleFloats(tag: String, data: FloatArray, w: Int, h: Int) {
    if (data.size < w * h) return
    val center = (h / 2) * w + (w / 2)
    val start = (center - 5).coerceAtLeast(0)
    val end = (center + 5).coerceAtMost(data.size)
    val vals = (start until end).map { "%.6f".format(data[it]) }
    Log.d(tag, "middle10 floats idx[$start..${end-1}]: ${vals.joinToString(",")}")
}

fun saveBitmapAsJpeg(
    context: Context,
    bitmap: Bitmap,
    displayName: String,
    iso: Int? = null,
    exposureTimeNs: Long? = null,
    aperture: Float? = null,
    focalLength: Float? = null,
    focalLength35mm: Int? = null,
    digitalZoomRatio: Double? = null
): Pair<String, Uri?> {
    val tStart = System.nanoTime()
    val resolver = context.contentResolver
    // 先压缩到缓存临时文件并写好 EXIF，再整体拷入 MediaStore：
    // 1) 避免部分 OEM（如 ColorOS）对 MediaStore pending 文件二次 openFileDescriptor("rw")
    //    改写 EXIF 失败或媒体库未重新扫描元数据；
    // 2) 保证 insert/IS_PENDING=0 时扫描到的是带完整 EXIF 的最终文件。
    val tempFile = File(context.cacheDir, "jpeg_save_${System.nanoTime()}.jpg")
    var uri: Uri? = null
    try {
        val tCompressStart = System.nanoTime()
        FileOutputStream(tempFile).use { out: OutputStream ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                throw java.io.IOException("Bitmap.compress returned false")
            }
        }
        val tCompressDone = System.nanoTime()
        writeJpegExif(
            context, tempFile, bitmap.width, bitmap.height,
            iso, exposureTimeNs, aperture, focalLength, focalLength35mm, digitalZoomRatio
        )
        val tExifDone = System.nanoTime()

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Camera")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val tInsertStart = System.nanoTime()
        val inserted = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw java.io.IOException("MediaStore insert failed")
        uri = inserted
        val tInsertDone = System.nanoTime()
        resolver.openOutputStream(inserted)?.use { out: OutputStream ->
            tempFile.inputStream().use { input -> input.copyTo(out) }
        } ?: throw java.io.IOException("MediaStore openOutputStream failed")
        val tCopyDone = System.nanoTime()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(inserted, values, null, null)
        }
        val tDone = System.nanoTime()
        Log.d("ClassicCamera", String.format("saveBitmapAsJpeg %s: compress(95)=%.1fms EXIF=%.1fms insert=%.1fms copy=%.1fms IS_PENDING=%.1fms total=%.1fms",
            displayName,
            (tCompressDone - tCompressStart) / 1_000_000.0,
            (tExifDone - tCompressDone) / 1_000_000.0,
            (tInsertDone - tInsertStart) / 1_000_000.0,
            (tCopyDone - tInsertDone) / 1_000_000.0,
            (tDone - tCopyDone) / 1_000_000.0,
            (tDone - tStart) / 1_000_000.0))
    } catch (e: Exception) {
        // 写入失败必须让调用方知道：以前这里静默吞掉并返回非空 uri，
        // 界面会假报"已保存"，相册里却什么都没有。
        Log.e("ClassicCamera", "saveBitmapAsJpeg failed: $displayName", e)
        try { uri?.let { resolver.delete(it, null, null) } } catch (_: Exception) {}
        return Pair(displayName, null)
    } finally {
        tempFile.delete()
    }
    return Pair(displayName, uri!!)
}

/**
 * 把拍照参数与设备信息写入 JPEG 的 EXIF。
 * 除了快门/ISO 等拍摄参数外，必须补齐 IFD0 的 Make/Model/DateTime/Software/Orientation：
 * 很多系统相册（OPPO/ColorOS 等）只有在 Make/Model 等标准字段存在时才会识别并展示 EXIF。
 */
private fun writeJpegExif(
    context: Context,
    file: File,
    width: Int,
    height: Int,
    iso: Int?,
    exposureTimeNs: Long?,
    aperture: Float?,
    focalLength: Float?,
    focalLength35mm: Int?,
    digitalZoomRatio: Double?
) {
    try {
        val exif = ExifInterface(file.absolutePath)
        val dateStr = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())

        val make = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        if (make.isNotEmpty()) exif.setAttribute(ExifInterface.TAG_MAKE, make)
        if (model.isNotEmpty()) exif.setAttribute(ExifInterface.TAG_MODEL, model)
        val versionName = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (_: Exception) { "" }
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Classic Camera ${versionName.trim()}".trim())
        // JPEG 像素已按设备朝向物理旋转，这里固定为正常方向
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, "1")
        exif.setAttribute(ExifInterface.TAG_DATETIME, dateStr)
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateStr)
        exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dateStr)
        if (width > 0) exif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
        if (height > 0) exif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
        // ColorSpace = 1 (sRGB)，用字符串避免低版本 SDK 缺常量
        exif.setAttribute("ColorSpace", "1")

        if (iso != null) exif.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, iso.toString())
        if (exposureTimeNs != null) {
            exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME,
                (exposureTimeNs.toDouble() / 1_000_000_000.0).toString())
        }
        if (aperture != null) {
            exif.setAttribute(ExifInterface.TAG_F_NUMBER, aperture.toString())
        }
        if (focalLength != null) {
            exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, focalLength.toString())
        }
        if (focalLength35mm != null) {
            exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, focalLength35mm.toString())
        }
        if (digitalZoomRatio != null) {
            // ExifInterface 的 RATIONAL 字段要求 "分子/分母" 形式
            exif.setAttribute(
                ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
                "${Math.round(digitalZoomRatio * 100)}/100"
            )
        }
        exif.saveAttributes()
    } catch (e: Exception) {
        Log.w("ClassicCamera", "write EXIF err", e)
    }
}

/**
 * 将 Bitmap 旋转指定角度（0/90/180/270）。
 * 用于拍照时根据手机朝向物理旋转 JPEG 输出像素。
 */
fun rotateBitmap(source: Bitmap, degrees: Int): Bitmap {
    if (degrees == 0 || degrees % 360 == 0) return source
    val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
    val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    if (rotated !== source) source.recycle()
    return rotated
}

