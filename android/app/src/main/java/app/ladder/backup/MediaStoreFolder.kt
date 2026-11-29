package app.ladder.backup

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException

/**
 * `下載/<folder>/` 經 MediaStore（不需要儲存權限）。寫法：插入一列 IS_PENDING 的暫存檔、寫完、刪掉舊的同名檔、
 * 再把暫存改名並解除 pending——中途當掉只會留下一個看不見的 pending 列（系統 7 天後自動清），舊檔不會變成半份。
 *
 * Android 10 以上 App 只看得到自己建立的列：重裝之後，舊安裝留下的 backup.json 看不到也蓋不掉，
 * 改名那一步會撞名，這時丟 [IOException] 說明要使用者手動處理。
 */
class MediaStoreFolder(private val resolver: ContentResolver, private val folder: String = FOLDER) : DocumentFolder {
  private val collection: Uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
  private val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$folder/"

  override val location: String = "下載/$folder"

  override fun write(name: String, bytes: ByteArray) {
    // 暫存名也以 .json 結尾：MediaStore 會替副檔名跟 MIME 不合的檔名補上 .json，名字就對不上了。
    val tmpName = name.removeSuffix(".json") + ".writing.json"
    find(tmpName, includePending = true)?.let { resolver.delete(it, null, null) }
    val values = ContentValues().apply {
      put(MediaStore.MediaColumns.DISPLAY_NAME, tmpName)
      put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
      put(MediaStore.MediaColumns.MIME_TYPE, MIME)
      put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val tmp = try {
      resolver.insert(collection, values)
    } catch (e: RuntimeException) {
      throw IOException("無法在 $location 建檔", e)
    } ?: throw IOException("無法在 $location 建檔")
    try {
      (resolver.openOutputStream(tmp, "w") ?: throw IOException("無法寫入 $location/$name")).use { it.write(bytes) }
    } catch (e: Exception) {
      runCatching { resolver.delete(tmp, null, null) }
      throw if (e is IOException) e else IOException("無法寫入 $location/$name", e)
    }
    find(name, includePending = false)?.let { resolver.delete(it, null, null) }
    val done = ContentValues().apply {
      put(MediaStore.MediaColumns.DISPLAY_NAME, name)
      put(MediaStore.MediaColumns.IS_PENDING, 0)
    }
    try {
      resolver.update(tmp, done, null, null)
    } catch (e: RuntimeException) {
      runCatching { resolver.delete(tmp, null, null) }
      throw IOException("$location/$name 是之前安裝的 App 留下的，這次安裝不能覆寫；請在檔案 App 把它改名或刪掉後再試", e)
    }
  }

  override fun read(name: String): ByteArray? {
    val uri = find(name, includePending = false) ?: return null
    return resolver.openInputStream(uri)?.use { it.readBytes() }
  }

  private fun find(name: String, includePending: Boolean): Uri? {
    val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
    val args = arrayOf(relativePath, name)
    val projection = arrayOf(MediaStore.MediaColumns._ID)
    val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val query = Bundle().apply {
        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
        if (includePending) putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
      }
      resolver.query(collection, projection, query, null)
    } else {
      @Suppress("DEPRECATION")
      val uri = if (includePending) MediaStore.setIncludePending(collection) else collection
      resolver.query(uri, projection, selection, args, null)
    }
    return cursor?.use { c ->
      if (c.moveToFirst()) Uri.withAppendedPath(collection, c.getLong(0).toString()) else null
    }
  }

  companion object {
    const val FOLDER = "0050加減碼"
    private const val MIME = "application/json"
  }
}
