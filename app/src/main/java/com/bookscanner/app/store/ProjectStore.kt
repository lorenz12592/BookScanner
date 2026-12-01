package com.bookscanner.app.store

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import com.bookscanner.app.doc.DocxWriter
import com.bookscanner.app.text.CleanPage
import com.bookscanner.app.text.OcrLine
import com.bookscanner.app.text.RawPage
import com.bookscanner.app.text.TextCleaner
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class Project(
    val id: String,
    var name: String,
    var fileName: String,
    val createdAt: Long,
    var updatedAt: Long,
    var publicUri: String?,
    val pages: MutableList<RawPage>,
)

class ExportResult(
    val cleanPages: List<CleanPage>,
    val localFile: File,
    val publicUri: Uri?,
)

/**
 * Keeps each book as JSON (raw OCR of every page) in the app's private storage,
 * and (re)writes the .docx into Downloads/BookScanner after every change.
 */
class ProjectStore(private val context: Context) {

    private val root = File(context.filesDir, "projects").apply { mkdirs() }

    fun dir(p: Project): File = File(root, p.id).apply { mkdirs() }

    fun localDocx(p: Project): File = File(dir(p), p.fileName)

    fun thumbFile(p: Project, page: RawPage): File? = page.thumbFile?.let { File(dir(p), it) }

    fun create(name: String): Project {
        val clean = name.trim().ifEmpty { "Book" }
        val now = System.currentTimeMillis()
        val p = Project(
            id = UUID.randomUUID().toString(),
            name = clean,
            fileName = fileNameFor(clean, now),
            createdAt = now,
            updatedAt = now,
            publicUri = null,
            pages = mutableListOf(),
        )
        save(p)
        return p
    }

    fun list(): List<Project> =
        (root.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .mapNotNull { load(it.name) }
            .sortedByDescending { it.updatedAt }

    fun load(id: String): Project? {
        val f = File(File(root, id), "project.json")
        if (!f.exists()) return null
        return try {
            val o = JSONObject(f.readText())
            val pagesJson = o.getJSONArray("pages")
            val pages = mutableListOf<RawPage>()
            for (i in 0 until pagesJson.length()) {
                val pj = pagesJson.getJSONObject(i)
                val lj = pj.getJSONArray("lines")
                val lines = ArrayList<OcrLine>(lj.length())
                for (k in 0 until lj.length()) {
                    val l = lj.getJSONArray(k)
                    lines.add(
                        OcrLine(
                            text = l.getString(0),
                            left = l.getDouble(1).toFloat(),
                            top = l.getDouble(2).toFloat(),
                            right = l.getDouble(3).toFloat(),
                            bottom = l.getDouble(4).toFloat(),
                        )
                    )
                }
                pages.add(
                    RawPage(
                        id = pj.getString("id"),
                        width = pj.getDouble("w").toFloat(),
                        height = pj.getDouble("h").toFloat(),
                        lines = lines,
                        thumbFile = if (pj.has("thumb")) pj.getString("thumb") else null,
                    )
                )
            }
            Project(
                id = o.getString("id"),
                name = o.getString("name"),
                fileName = o.getString("fileName"),
                createdAt = o.getLong("createdAt"),
                updatedAt = o.getLong("updatedAt"),
                publicUri = if (o.has("publicUri")) o.getString("publicUri") else null,
                pages = pages,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Cannot read project $id", e)
            null
        }
    }

    fun save(p: Project) {
        p.updatedAt = System.currentTimeMillis()
        val o = JSONObject()
        o.put("id", p.id)
        o.put("name", p.name)
        o.put("fileName", p.fileName)
        o.put("createdAt", p.createdAt)
        o.put("updatedAt", p.updatedAt)
        p.publicUri?.let { o.put("publicUri", it) }
        val pages = JSONArray()
        for (page in p.pages) {
            val pj = JSONObject()
            pj.put("id", page.id)
            pj.put("w", page.width.toDouble())
            pj.put("h", page.height.toDouble())
            page.thumbFile?.let { pj.put("thumb", it) }
            val lines = JSONArray()
            for (l in page.lines) {
                val lj = JSONArray()
                lj.put(l.text)
                lj.put(l.left.toDouble())
                lj.put(l.top.toDouble())
                lj.put(l.right.toDouble())
                lj.put(l.bottom.toDouble())
                lines.put(lj)
            }
            pj.put("lines", lines)
            pages.put(pj)
        }
        o.put("pages", pages)

        val d = dir(p)
        val tmp = File(d, "project.json.tmp")
        tmp.writeText(o.toString())
        val target = File(d, "project.json")
        if (!tmp.renameTo(target)) {
            target.writeText(o.toString())
            tmp.delete()
        }
    }

    fun delete(p: Project) {
        p.publicUri?.let {
            try {
                context.contentResolver.delete(Uri.parse(it), null, null)
            } catch (e: Exception) {
                Log.w(TAG, "Could not delete public copy", e)
            }
        }
        dir(p).deleteRecursively()
    }

    /** Removes the last page. Returns false if there was nothing to remove. */
    fun removeLastPage(p: Project): Boolean {
        if (p.pages.isEmpty()) return false
        val page = p.pages.removeAt(p.pages.lastIndex)
        thumbFile(p, page)?.delete()
        save(p)
        return true
    }

    /** Rebuilds the whole .docx from all pages and writes it to app storage + Downloads/BookScanner. */
    fun exportDocx(p: Project): ExportResult {
        val clean = TextCleaner.process(p.pages)
        val bytes = DocxWriter.build(p.name, clean)
        val local = localDocx(p)
        local.writeBytes(bytes)
        val uri = writePublicCopy(p, bytes)
        return ExportResult(clean, local, uri)
    }

    /** The real file in Downloads/BookScanner (always fresh in Word); app copy as fallback. */
    fun openUri(p: Project): Uri = p.publicUri?.let { Uri.parse(it) } ?: shareUri(p)

    /** content:// Uri other apps (Word, Gmail, ...) can open. */
    fun shareUri(p: Project): Uri =
        FileProvider.getUriForFile(context, context.packageName + ".files", localDocx(p))

    private fun writePublicCopy(p: Project, bytes: ByteArray): Uri? {
        val resolver = context.contentResolver
        val existing = p.publicUri
        if (existing != null) {
            try {
                val uri = Uri.parse(existing)
                val os = resolver.openOutputStream(uri, "wt")
                if (os != null) {
                    os.use { it.write(bytes) }
                    return uri
                }
            } catch (e: Exception) {
                Log.w(TAG, "Public copy gone, creating a new one", e)
            }
        }
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, p.fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, DocxWriter.MIME)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BookScanner")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore insert failed")
            try {
                val os = resolver.openOutputStream(uri, "wt") ?: throw IOException("No output stream")
                os.use { it.write(bytes) }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            p.publicUri = uri.toString()
            save(p)
            uri
        } catch (e: Exception) {
            Log.e(TAG, "Could not write to Downloads", e)
            null
        }
    }

    companion object {
        private const val TAG = "ProjectStore"

        fun fileNameFor(name: String, time: Long): String {
            val safe = name.trim()
                .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "")
                .replace(Regex("\\s+"), " ")
                .take(80)
                .ifEmpty { "Book" }
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(time))
            return "$safe $date.docx"
        }
    }
}
