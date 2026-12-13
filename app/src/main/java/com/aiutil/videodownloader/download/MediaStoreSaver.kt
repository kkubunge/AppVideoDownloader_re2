package com.aiutil.videodownloader.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * 완성된 파일을 사용자가 볼 수 있는 곳(Movies/꺼벙이 다운로더)으로 옮긴다.
 *
 * 받는 동안에는 앱 전용 캐시에 두고, 끝났을 때만 공용 저장소로 옮긴다. 그래야 중간에 끊긴
 * 파일이 갤러리에 나타나지 않고, 이어받기 로직도 단순해진다.
 */
object MediaStoreSaver {

    private const val FOLDER = "꺼벙이 다운로더"

    /** 이름 충돌로 거절당했을 때 번호를 바꿔 다시 시도할 횟수. */
    private const val NAME_ATTEMPTS = 5

    data class Saved(val uri: Uri, val displayPath: String)

    @Throws(IOException::class)
    fun save(context: Context, source: File, displayName: String, mimeType: String): Saved {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return saveToPublicDirectory(context, source, displayName)
        }

        // 같은 이름이 이미 있으면 저장소가 "Failed to build unique file"로 거절한다.
        // 번호를 붙여 몇 번 더 시도한다.
        var lastError: Throwable? = null
        repeat(NAME_ATTEMPTS) { attempt ->
            val name = if (attempt == 0) displayName else numbered(displayName, attempt)
            try {
                return saveViaMediaStore(context, source, name, mimeType)
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IOException(
            "저장소에 파일을 만들지 못했습니다: ${lastError?.message ?: "알 수 없는 오류"}",
            lastError,
        )
    }

    private fun numbered(displayName: String, index: Int): String {
        val base = displayName.substringBeforeLast('.', displayName)
        val ext = displayName.substringAfterLast('.', "")
        return if (ext.isEmpty()) "$base-$index" else "$base-$index.$ext"
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveViaMediaStore(
        context: Context,
        source: File,
        displayName: String,
        mimeType: String,
    ): Saved {
        val resolver = context.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relativePath = "${Environment.DIRECTORY_MOVIES}/$FOLDER"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, mimeType)
            put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: throw IOException("저장소에 항목을 만들지 못했다")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(source).use { input -> input.copyTo(out, DEFAULT_BUFFER_SIZE) }
            } ?: throw IOException("저장소에 쓸 수 없다")
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }

        resolver.update(uri, ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }, null, null)

        source.delete()
        return Saved(uri, "$relativePath/$displayName")
    }

    /** Android 9 이하. 공용 Movies 폴더에 직접 쓰고 미디어 스캐너에 알린다. */
    private fun saveToPublicDirectory(context: Context, source: File, displayName: String): Saved {
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("폴더를 만들지 못했다: $dir")

        val target = uniqueFile(dir, displayName)
        FileOutputStream(target).use { out ->
            FileInputStream(source).use { input -> input.copyTo(out, DEFAULT_BUFFER_SIZE) }
        }
        source.delete()

        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
        return Saved(Uri.fromFile(target), target.absolutePath)
    }

    /** 같은 이름이 있으면 `이름 (1).mp4` 처럼 번호를 붙인다. */
    private fun uniqueFile(dir: File, displayName: String): File {
        val base = displayName.substringBeforeLast('.', displayName)
        val ext = displayName.substringAfterLast('.', "")
        val suffix = if (ext.isEmpty()) "" else ".$ext"

        var candidate = File(dir, displayName)
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($counter)$suffix")
            counter++
        }
        return candidate
    }

    /**
     * 영상과 같은 폴더(`Movies/꺼벙이 다운로더`)에 `.ko.srt` 자막 파일을 생성하거나
     * [existingUri]가 있으면 동일 파일을 덮어쓰기(점진 저장)한다.
     */
    fun saveOrUpdateSubtitle(
        context: Context,
        existingUri: Uri?,
        baseVideoFileName: String,
        targetLang: String,
        srtContent: String,
    ): Uri? {
        if (srtContent.isBlank()) return existingUri
        val base = baseVideoFileName.substringBeforeLast('.', baseVideoFileName).ifBlank { "subtitle" }
        val srtFileName = "$base.$targetLang.srt"
        val bytes = srtContent.toByteArray(Charsets.UTF_8)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
            if (!dir.exists() && !dir.mkdirs()) return null
            val target = File(dir, srtFileName)
            target.writeBytes(bytes)
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
            return Uri.fromFile(target)
        }

        val resolver = context.contentResolver
        if (existingUri != null) {
            val updated = runCatching {
                resolver.openOutputStream(existingUri, "wt")?.use { out ->
                    out.write(bytes)
                    out.flush()
                } != null
            }.getOrDefault(false)
            if (updated) return existingUri
        }

        val relativePath = "${Environment.DIRECTORY_MOVIES}/$FOLDER"
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, srtFileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: throw IOException("자막 출력 스트림 열기 실패")
            resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /**
     * 저장된 영상 파일([uriString])이 기기에 실제로 남아 있는지 확인한다.
     *
     * 갤러리·내 파일·외부 플레이어에서 삭제되었거나(휴지통 이동 포함) MediaStore에서
     * 사라진 경우 `false`를 반환한다. 알 수 없는 권한 예외 시에는 오삭제 방지를 위해 `true`를 유지한다.
     */
    fun exists(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        if (uri.scheme == "file") {
            val path = uri.path ?: return false
            val file = File(path)
            return file.exists() && file.length() > 0L
        }
        if (uri.scheme != "content") return true

        val resolver = context.contentResolver
        // 1) MediaStore 행 존재 여부 확인 (Android 11+ 휴지통 이동 시 기본 쿼리에서 제외되므로 0건 반환)
        try {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return false
            } ?: return false
        } catch (_: SecurityException) {
            return true
        } catch (_: IllegalArgumentException) {
            return false
        } catch (_: Throwable) {
            // 쿼리가 실패해도 실제 디스크립터 열기로 한 번 더 확인한다.
        }

        // 2) 실제 파일 디스크립터 확인 (행만 남고 실물 파일이 지워진 경우까지 걸러낸다)
        return try {
            resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                afd.length != 0L
            } ?: false
        } catch (_: java.io.FileNotFoundException) {
            false
        } catch (_: SecurityException) {
            true
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * 영상 삭제 시 동반된 `.ko.srt`(및 같은 이름의 `.srt`/`.vtt`/`.ass`) 자막 파일도 함께 삭제한다.
     */
    fun deleteCompanionSubtitles(
        context: Context,
        subtitleOutputUri: String?,
        baseVideoFileName: String,
    ) {
        if (!subtitleOutputUri.isNullOrBlank()) {
            runCatching {
                val parsed = Uri.parse(subtitleOutputUri)
                if (parsed.scheme == "file") {
                    parsed.path?.let { File(it).delete() }
                } else {
                    context.contentResolver.delete(parsed, null, null)
                }
            }
        }

        val base = baseVideoFileName.substringBeforeLast('.', baseVideoFileName).trim()
        if (base.isEmpty()) return

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
            if (dir.isDirectory) {
                dir.listFiles().orEmpty().forEach { f ->
                    val name = f.name
                    val ext = f.extension.lowercase()
                    if (ext in setOf("srt", "vtt", "ass", "ssa") &&
                        (f.nameWithoutExtension.equals(base, ignoreCase = true) ||
                            name.startsWith("$base.", ignoreCase = true))
                    ) {
                        runCatching { f.delete() }
                    }
                }
            }
            return
        }

        val resolver = context.contentResolver
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relPathPrefix = "${Environment.DIRECTORY_MOVIES}/$FOLDER%"
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND " +
            "(${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} = ?)"
        val args = arrayOf(relPathPrefix, "$base.%", "$base.srt")

        runCatching {
            resolver.query(collection, projection, selection, args, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val subExts = setOf("srt", "vtt", "ass", "ssa")
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol).orEmpty()
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext in subExts) {
                        val id = cursor.getLong(idCol)
                        val itemUri = Uri.withAppendedPath(collection, id.toString())
                        runCatching { resolver.delete(itemUri, null, null) }
                    }
                }
            }
        }
    }
}
