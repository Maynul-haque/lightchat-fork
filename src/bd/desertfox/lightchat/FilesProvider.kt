package bd.desertfox.lightchat

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/** Minimal androidx-free file provider over the app's attachments folder. */
/** P1-38: the provider's path rule, pure so the JVM tests can pin it.
 *  The old check (`canonicalPath.startsWith(root.canonicalPath)`) let a
 *  sibling directory through — "files_evil" startsWith "files" — and write
 *  mode could reach the whole filesDir, not just attachments. Now the
 *  prefixes are separator-terminated: WRITE is confined to the attachments
 *  subtree (the camera capture writes there), READ also allows the
 *  downloads subtree (the download-and-open flow reads files there — named
 *  here per the brief; there are no other provider callers). */
internal fun providerFileFor(root: File, relIn: String?, modeWrite: Boolean): File {
    val rel = relIn?.trimStart('/') ?: ""
    if (rel.isEmpty()) return File(root, "nonexistent")
    val f = File(root, rel)
    return try {
        val canon = f.canonicalPath
        val attPrefix = File(root, "attachments").canonicalPath + File.separator
        val dlPrefix = File(root, "downloads").canonicalPath + File.separator
        val ok = if (canon.startsWith(attPrefix)) true
                 else !modeWrite && canon.startsWith(dlPrefix)
        if (ok) f else File(root, "nonexistent")
    } catch (e: Exception) { File(root, "nonexistent") }
}

class FilesProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun fileFor(uri: Uri): File =
        providerFileFor(context!!.filesDir, uri.path, modeWrite = false)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        // P1-38: WRITE has its own, tighter rule — see providerFileFor.
        val f = providerFileFor(context!!.filesDir, uri.path, modeWrite = mode.contains('w'))
        if (mode.contains('w')) {
            // v0.6.1: the camera app opens the pending photo for WRITE, and
            // the file does not exist yet — it is only a File object until
            // the camera writes it. Create it and open read/write; before
            // this, openFile returned null for a missing file and always
            // opened read-only, so the capture could never be saved.
            // providerFileFor() confines write paths to the attachments
            // subtree (P1-38), so the write mode is safe.
            return try {
                f.parentFile?.mkdirs()
                // P2-A: a rewrite used to leave stale trailing bytes behind
                // (a shorter camera capture over a longer old file corrupted
                // it) — truncate on open.
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_WRITE or
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
            } catch (e: Exception) { null }
        }
        // P2-A: opening a directory (attachments/sub) used to throw past
        // the caller instead of returning null.
        if (!f.exists() || f.isDirectory) return null
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String =
        Attachments.mimeFromName(fileFor(uri).name).ifEmpty { "application/octet-stream" }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?,
                       args: Array<String>?, order: String?): Cursor? {
        val f = fileFor(uri)
        val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        c.addRow(arrayOf(f.name, f.length()))
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        args: Array<String>?): Int = 0
}
