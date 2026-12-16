package bd.desertfox.lightchat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** v1.0.0: full backup in one JSON file — providers, settings, stats, chats.
 *  Export writes a single document; restore replaces the store files and
 *  reloads, so the phone can be set up from a backup in one tap. */
/** R2 (Muse regression, Dec 15): java.util.Base64 needs API 26 and
 *  InputStream.readNBytes needs API 33 — the app min-sdk is 24 with no
 *  desugaring, so backup export/restore crashed with an uncaught
 *  NoClassDefFoundError on every device below those levels. Same wire
 *  format, hand-rolled in pure Kotlin: standard NO_WRAP base64, strict
 *  decode (null on any bad character, bad length or misplaced '='), so
 *  restore keeps counting corrupt payloads as skipped instead of
 *  crashing. */
internal object B64 {
    private const val ALPHA = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val REV = IntArray(128) { -1 }.also { t -> for (i in ALPHA.indices) t[ALPHA[i].code] = i }

    fun encode(src: ByteArray): String {
        val out = StringBuilder((src.size + 2) / 3 * 4)
        var i = 0
        while (i + 3 <= src.size) {
            val n = ((src[i].toInt() and 0xFF) shl 16) or
                ((src[i + 1].toInt() and 0xFF) shl 8) or (src[i + 2].toInt() and 0xFF)
            out.append(ALPHA[(n ushr 18) and 63]).append(ALPHA[(n ushr 12) and 63])
                .append(ALPHA[(n ushr 6) and 63]).append(ALPHA[n and 63])
            i += 3
        }
        val rem = src.size - i
        if (rem == 1) {
            val n = (src[i].toInt() and 0xFF) shl 16
            out.append(ALPHA[(n ushr 18) and 63]).append(ALPHA[(n ushr 12) and 63]).append("==")
        } else if (rem == 2) {
            val n = ((src[i].toInt() and 0xFF) shl 16) or ((src[i + 1].toInt() and 0xFF) shl 8)
            out.append(ALPHA[(n ushr 18) and 63]).append(ALPHA[(n ushr 12) and 63])
                .append(ALPHA[(n ushr 6) and 63]).append('=')
        }
        return out.toString()
    }

    fun decode(s: String): ByteArray? {
        val n = s.length
        if (n == 0) return ByteArray(0)
        if (n % 4 != 0) return null
        var pad = 0
        if (s[n - 1] == '=') pad++
        if (s[n - 2] == '=') pad++
        val lastData = n - pad
        val out = ByteArray(n / 4 * 3 - pad)
        var o = 0
        var i = 0
        while (i < n) {
            var acc = 0
            for (k in 0 until 4) {
                val c = s[i + k]
                if (c == '=') {
                    if (i + k < lastData) return null
                    acc = acc shl 6
                } else {
                    val v = if (c.code < 128) REV[c.code] else -1
                    if (v < 0) return null
                    acc = acc shl 6 or v
                }
            }
            out[o] = ((acc ushr 16) and 0xFF).toByte()
            if (o + 1 < out.size) out[o + 1] = ((acc ushr 8) and 0xFF).toByte()
            if (o + 2 < out.size) out[o + 2] = (acc and 0xFF).toByte()
            o += 3
            i += 4
        }
        return out
    }
}

object Backup {
    const val VERSION = 1

    private fun read(ctx: Context, name: String): String =
        try { File(ctx.filesDir, name).readText() } catch (e: Exception) { "" }

    private fun write(ctx: Context, name: String, text: String) {
        File(ctx.filesDir, name).writeText(text)
    }

    fun build(ctx: Context): String {
        // P1-4: the store files on disk can be up to a debounce window behind
        // the in-memory state — a backup exported right after a mutation used
        // to miss the latest edits. Flush synchronously first, so the files
        // read below are current. (The export itself runs off the UI thread —
        // the SettingsActivity caller moved it there.)
        val preFlushOk = try { Store.saveNow(); true } catch (e: Exception) {
            TraceLog.log("backup", "pre-export flush failed: " + e.javaClass.simpleName)
            false
        }
        // Follow-up (Muse item 4): a failed pre-flush or still-set dirty
        // flags mean the two files below are NOT the current state — the
        // old code exported them anyway. Refuse instead: nothing stale is
        // written, and the refusal also makes the config/chats pair below a
        // settled read (both files read only after a clean flush).
        if (!preFlushOk || Store.dirtyPending()) {
            lastExportWarning = "WARNING: the app could not finish saving before the export — " +
                "the backup was NOT written. Try again; if it keeps failing, saving itself is failing."
            Store.log("backup export: " + lastExportWarning)
            TraceLog.log("backup", lastExportWarning!!)
            return ""
        }
        // Muse residual A4 (Dec 15): read BOTH store files in one atomic
        // store-lock hold — two separate reads let a flush land between
        // them and publish a mixed-generation backup.
        val snap = Store.backupFileSnapshot(ctx)
        if (snap == null) {
            lastExportWarning = "WARNING: the store files could not be read — the backup was NOT written."
            Store.log("backup export: " + lastExportWarning)
            TraceLog.log("backup", lastExportWarning!!)
            return ""
        }
        // P2-13: a corrupt config used to export silently as {} — a backup
        // that restores as "no providers". Refuse instead: the caller shows
        // lastExportWarning and writes nothing.
        val cfg: JSONObject = try { JSONObject(snap.first) }
            catch (e: Exception) {
                lastExportWarning = "WARNING: config.json is corrupt — the backup was NOT written " +
                    "(restoring it would have wiped every provider). Fix or restore the config first."
                Store.log("backup export: " + lastExportWarning)
                TraceLog.log("backup", lastExportWarning!!)
                return ""
            }
        // P0-4: keys live on disk as "enc1:" ciphertext bound to THIS device's
        // keystore. A backup carrying them restores to nothing on another
        // device or after a reinstall — and the next save then persists the
        // emptiness over the real keys. Export decrypts instead, so the file
        // is portable and the export dialog's plain-text warning is true.
        val brokenExport = decryptKeyFields(cfg)
        lastExportWarning = if (brokenExport.isEmpty()) null else
            "WARNING: " + brokenExport.size + " key(s) could not be decrypted on this device (" +
            brokenExport.joinToString(", ") + "); they were left as ciphertext in the backup"
        if (lastExportWarning != null) {
            Store.log("backup export: " + lastExportWarning)
            TraceLog.log("backup", lastExportWarning!!)
        }
        // P1-3: a corrupt chats.json used to export silently as an empty
        // chats array — a backup that "succeeds" and then wipes every chat on
        // restore. Refuse the export like the corrupt-config path does: the
        // caller shows lastExportWarning and nothing is written.
        val chats: JSONArray = try { JSONArray(snap.second) }
            catch (e: Exception) {
                lastExportWarning = "WARNING: chats.json is corrupt — the backup was NOT written " +
                    "(restoring it would have wiped every chat). Fix the app data or export after a repair first."
                Store.log("backup export: " + lastExportWarning)
                TraceLog.log("backup", lastExportWarning!!)
                return ""
            }
        // Muse follow-up (22:03 gap list): attachment FILES ride in the
        // backup now, capped — so restoring on a fresh device no longer
        // drops every attachment ref because the files are missing.
        val body = JSONObject()
            .put("app", "LightChat")
            .put("backupVersion", VERSION)
            .put("exportedAt", System.currentTimeMillis())
            .put("config", cfg)
            .put("chats", chats)
        var attSkipped = 0
        var attMissing = 0
        var attHostile = 0
        var attUnreadable = 0
        try {
            val det = ArrayList<String>()
            val (atts, skipped) = collectAtts(chats, Attachments.dir(ctx), detail = det)
            if (atts.length() > 0) body.put("atts", atts)
            attSkipped = skipped
            attMissing = det.count { it.startsWith("skip missing on export") }
            attHostile = det.count { it.startsWith("skip hostile path") }
            attUnreadable = det.count { it.startsWith("skip unreadable") }
            var logged = 0
            for (d in det) {
                if (logged < 10) { TraceLog.log("backup", d); logged++ }
            }
            if (det.size > 10) TraceLog.log("backup", "... and " + (det.size - 10) + " more attachment skips")
        } catch (e: Exception) {
            // C5 r3 (owner residue, Dec 15): a collect crash used to leave the
            // export with NO atts section and only a trace line — the user
            // shipped a backup that silently restored without any attachment
            // files. The export's warning channel now carries it too.
            val w = "WARNING: attachment collection failed (" + e.javaClass.simpleName +
                ") — this backup contains NO attachment files"
            lastExportWarning = if (lastExportWarning == null) w else lastExportWarning + "; " + w
            TraceLog.log("backup", w)
        }
        val out = body.toString()
        // P1-16: the other half of the shallow-validation bug — a backup the
        // importer will refuse (over the 20 MB restore cap) must not be
        // produced silently. Chosen: WARN at export through the existing
        // lastExportWarning channel; the cap itself is untouched (raising or
        // streaming it was not chosen).
        if (out.length > 20 * 1024 * 1024) {
            val over = "WARNING: backup is " + (out.length / (1024 * 1024)) +
                " MB — over the 20 MB restore cap, importing it will be refused"
            lastExportWarning = if (lastExportWarning == null) over else lastExportWarning + "; " + over
            Store.log("backup export: " + over)
            TraceLog.log("backup", over)
        }
        // Export-side warning (same follow-up): the user must know which
        // attachment refs a restore will NOT be able to serve.
        if (attSkipped > 0) {
            // G1/C5 r5 (owner residue): the parts list named only missing /
            // hostile / over-budget, so an unreadable-only export warned
            // "left out ()" with an empty reason. exportSkipParts names
            // every bucket, unreadable included.
            val parts = exportSkipParts(attSkipped, attMissing, attHostile, attUnreadable)
            val sk = "WARNING: " + attSkipped + " attachment file(s) were left out of the backup (" +
                parts.joinToString(", ") + ") — those refs will restore without their files"
            lastExportWarning = if (lastExportWarning == null) sk else lastExportWarning + "; " + sk
            Store.log("backup export: " + sk)
            TraceLog.log("backup", sk)
        }
        return out
    }

    /** File budget for the attachment payloads carried inside one backup:
     *  raw file bytes; base64 inflates them 4/3 inside the JSON. */
    internal const val ATT_BACKUP_BUDGET = 8L * 1024 * 1024

    /** C5 r4: the export warning's "over the budget" bucket — skips that
     *  are neither missing, hostile-path, nor unreadable. Pure so the JVM
     *  suite pins the label math (an unreadable skip used to be mislabelled
     *  "over budget"). */
    internal fun overBudgetSkips(skipped: Int, missing: Int, hostile: Int, unreadable: Int): Int =
        skipped - missing - hostile - unreadable

    /** G1/C5 r5: every named reason in the export warning, in bucket
     *  order. Pure so the the JVM suite pins the unreadable-only shape (the
     *  old inline list omitted unreadable and produced "left out ()"). */
    internal fun exportSkipParts(skipped: Int, missing: Int, hostile: Int,
                                 unreadable: Int): List<String> {
        val parts = ArrayList<String>()
        if (missing > 0) parts.add(missing.toString() + " missing on this device")
        if (hostile > 0) parts.add(hostile.toString() + " with an unusable path")
        if (unreadable > 0) parts.add(unreadable.toString() + " unreadable on this device")
        val overN = overBudgetSkips(skipped, missing, hostile, unreadable)
        if (overN > 0) parts.add(overN.toString() + " over the " +
            (ATT_BACKUP_BUDGET / (1024 * 1024)) + " MB file budget")
        return parts
    }

    /** Testable core of the attachment export: every unique attachment path
     *  the chats JSON references, whose file exists under `home`, base64-
     *  encoded until `budget` raw bytes are used up. Returns (atts array,
     *  skipped count). Paths are sanitized on BOTH ends — a stored path is a
     *  bare generated filename; anything carrying a separator never came
     *  from this app and is skipped, never resolved. */
    internal fun collectAtts(chats: JSONArray, home: File,
                             budget: Long = ATT_BACKUP_BUDGET,
                             detail: MutableList<String>? = null): Pair<JSONArray, Int> {
        val paths = LinkedHashSet<String>()
        for (ci in 0 until chats.length()) {
            val conv = chats.optJSONObject(ci) ?: continue
            // G1 (Muse, Dec 15): chats serialise under "messages"
            // (Models.kt Conversation.toJson) — reading "msgs" collected
            // nothing in production and restore silently lost every
            // attachment file.
            val msgs = conv.optJSONArray("messages") ?: continue
            for (mi in 0 until msgs.length()) {
                val m = msgs.optJSONObject(mi) ?: continue
                val atts = m.optJSONArray("atts") ?: continue
                for (ai in 0 until atts.length()) {
                    val a = atts.optJSONObject(ai) ?: continue
                    val p = a.optString("path")
                    if (p.isNotEmpty()) paths.add(p)
                    // C5: scanned-PDF page images are separate files the
                    // chats JSON also references ("pages") — they ride in
                    // the backup too, or a restore would keep the PDF but
                    // lose its page renders.
                    val pages = a.optJSONArray("pages")
                    if (pages != null) for (pi in 0 until pages.length()) {
                        val pp = pages.optString(pi)
                        if (pp.isNotEmpty()) paths.add(pp)
                    }
                }
            }
        }
        val out = JSONArray()
        var used = 0L
        var missing = 0
        var hostile = 0
        var over = 0
        var unreadable = 0
        for (p in paths) {
            if (p.contains('/') || p.contains('\\') || p.contains("..")) {
                hostile++
                detail?.add("skip hostile path: " + p)
                continue
            }
            val f = File(home, p)
            if (!f.exists()) {
                // C5: no silent skip — a missing file is COUNTED and named,
                // so the export warning can say what a restore will miss.
                missing++
                detail?.add("skip missing on export: " + p)
                continue
            }
            // G1/C5 r5 (owner residue): classify unreadable BEFORE the
            // budget check. A directory at the path (or a permission-denied
            // file) near a full budget used to be labelled "skip over
            // budget" without any read attempt, so the warning blamed the
            // budget for a file that could not be READ at all. No charge is
            // made here, so nothing is refunded and `used` never goes
            // negative (the C5 r4 ledger bug). A readable regular file that
            // still fails mid-read is caught and refunded below.
            if (!f.isFile || !f.canRead()) {
                unreadable++
                detail?.add("skip unreadable: " + p)
                continue
            }
            if (used + f.length() > budget) {
                over++
                detail?.add("skip over budget: " + p)
                continue
            }
            used += f.length()
            // C5: chunked encode — the old readBytes()+encodeToString()
            // held the raw bytes AND the whole base64 string in memory at
            // once (an 8 MB file peaked at ~19 MB); chunked encoding holds
            // only the output string.
            val sb = StringBuilder((f.length() * 4 / 3 + 8).toInt().coerceAtLeast(16))
            // R2 (Muse, Dec 15): java.util.Base64 (API 26+) and
            // InputStream.readNBytes (API 33+) both crash API 24-32 with no
            // desugaring — the encode is now the hand-rolled B64 and the
            // read loop fills the buffer with plain InputStream.read.
            val buf = ByteArray(9216)  // multiple of 3 — no padding mid-stream
            try {
                java.io.FileInputStream(f).use { ins ->
                    while (true) {
                        var n = 0
                        while (n < buf.size) {
                            val r = ins.read(buf, n, buf.size - n)
                            if (r <= 0) break
                            n += r
                        }
                        if (n == 0) break
                        if (n == buf.size) sb.append(B64.encode(buf))
                        else { sb.append(B64.encode(buf.copyOf(n))); break }
                    }
                }
            } catch (e: Exception) {
                // Muse residual C5 r2 (Dec 15): ONE unreadable file used to
                // throw out of collectAtts — the export's caller catch then
                // dropped the WHOLE atts section and nothing told the user.
                // The unreadable file is a counted, named skip now, like the
                // missing/hostile/over buckets.
                // C5 r3 (owner residue, Dec 15): the unreadable file's size
                // was already charged against the budget above — leaving it
                // charged mislabelled later files as "skip over budget" when
                // the real problem was the one unreadable file.
                used -= f.length()
                unreadable++
                detail?.add("skip unreadable: " + p)
                continue
            }
            out.put(JSONObject().put("p", p).put("b", sb.toString()))
        }
        return out to (missing + hostile + over + unreadable)
    }

    /** Own restore-side budget: a backup file can come from anywhere, so
     *  the restore never decodes more RAW attachment bytes than an export
     *  would have carried (Muse regression, group-5 — the restore used to
     *  decode every payload into memory with no cap at all). */
    internal const val ATT_RESTORE_BUDGET = 8L * 1024 * 1024

    /** Testable core of the attachment restore: writes the backup's
     *  attachment FILES into `home` before the prune pass — tmp+rename,
     *  existing files left untouched, hostile paths skipped, and every
     *  entry that cannot be taken (over budget, corrupt base64, failed
     *  write) COUNTED as skipped instead of silently dropped (Muse
     *  regression, group-5). Returns (written, skipped). */
    internal fun restoreAttFiles(j: JSONObject, home: File,
                                 budget: Long = ATT_RESTORE_BUDGET,
                                 detail: MutableList<String>? = null): Pair<Int, Int> {
        val atts = j.optJSONArray("atts") ?: return 0 to 0
        var n = 0
        var skipped = 0
        var used = 0L
        home.mkdirs()
        for (i in 0 until atts.length()) {
            // C5 r4 (owner residue): a non-object entry (a string, a number)
            // used to `continue` silently — uncounted, invisible in the
            // restore summary. It is a counted, named skip like the rest.
            val a = atts.optJSONObject(i)
            if (a == null) {
                skipped++
                detail?.add("restore skip non-object entry: #" + i)
                continue
            }
            val p = a.optString("p")
            val b = a.optString("b")
            if (p.isEmpty() || b.isEmpty()) {
                // C5 r3: an empty entry is a counted skip, not a silent hole
                // — the restore summary must include it.
                skipped++
                detail?.add("restore skip empty entry: " + if (p.isEmpty()) "#" + i else p)
                continue
            }
            if (p.contains('/') || p.contains('\\') || p.contains("..")) {
                skipped++; detail?.add("restore skip hostile path: " + p); continue
            }
            val target = File(home, p)
            // Muse residual C5 r2 (Dec 15): the old same-size early-continue
            // let a STALE file of the same length win — a truncated or
            // corrupt write of the right size stayed forever. The backup's
            // bytes are written every time now; restore is rare and already
            // budget-capped, so the rewrite cost is acceptable.
            // base64 inflates 4/3; a payload larger than the whole budget
            // cannot fit — skipped WITHOUT decoding it into memory.
            val rawEst = b.length.toLong() * 3L / 4L
            if (used + rawEst > budget) { skipped++; detail?.add("restore skip over budget: " + p); continue }
            val bytes = B64.decode(b)
            if (bytes == null) { skipped++; detail?.add("restore skip corrupt base64: " + p); continue }
            used += bytes.size
            val tmp = File(home, p + ".rest")
            try {
                java.io.FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                if (tmp.renameTo(target)) {
                    n++
                } else {
                    // C5 r3: renameTo fails across filesystems (tmp and home
                    // on different mounts) — fall back to a stream copy
                    // before calling the entry skipped.
                    // C5 r4 (owner residue): the copy used to write the
                    // target directly and, on failure, DELETE it — a file
                    // the device already had was destroyed by a restore that
                    // never landed. The copy now goes to a second tmp and
                    // only a complete file ever replaces the target; a
                    // failure deletes the tmps and leaves the target alone.
                    val tmp2 = File(home, p + ".rest2")
                    try {
                        java.io.FileInputStream(tmp).use { ins ->
                            java.io.FileOutputStream(tmp2).use { out -> ins.copyTo(out) }
                        }
                        if (tmp2.renameTo(target)) n++ else {
                            skipped++
                            detail?.add("restore rename+copy failed: " + p)
                        }
                    } catch (ce: Exception) {
                        skipped++
                        detail?.add("restore rename+copy failed: " + p)
                    } finally {
                        tmp2.delete()
                        tmp.delete()
                    }
                }
            } catch (e: Exception) { tmp.delete(); skipped++; detail?.add("restore write failed: " + p) }
        }
        return n to skipped
    }

    /** P2-A: drop attachment refs whose backing file does not exist under
     *  home. Mutates the conversations in place; returns how many refs were
     *  dropped. Testable core for Store.pruneMissingAttachments (restore). */
    internal fun pruneMissingAtts(chats: List<Conversation>, home: File): Int {
        var dropped = 0
        for (c in chats) for (m in c.messages) {
            val before = m.atts.size
            m.atts.removeAll { !File(home, it.path).exists() }
            dropped += before - m.atts.size
            // C5: page-image refs of a kept attachment whose render files
            // are gone are stale — pagesFor() re-renders on demand, so the
            // dead names must not survive a restore.
            for (a in m.atts) {
                val pb = a.pagePaths.size
                if (pb > 0) {
                    a.pagePaths.removeAll { !File(home, it).exists() }
                    dropped += pb - a.pagePaths.size
                }
            }
        }
        return dropped
    }

    /** P1-16: the full structural check a restore must pass BEFORE anything
     *  is written. Returns the refusal message when the backup must not be
     *  applied, null when both sections are present and well-formed (empty
     *  arrays are valid — a fresh install exports them). Pure, so the JVM
     *  tests can pin every refusal. The old defaults were destructive: a
     *  missing "chats" restored [] (all chats gone) and an empty config {}
     *  wiped the providers — both reporting "Restored". */
    fun validateBackup(text: String): String? {
        if (text.isBlank())
            return "Invalid backup: empty file — nothing was restored"
        if (text.length > 20 * 1024 * 1024)
            return "Invalid backup: larger than the 20 MB restore cap — nothing was restored"
        val j = try { JSONObject(text) }
            catch (e: Exception) { return "Invalid backup: not valid JSON — nothing was restored" }
        if (j.optString("app") != "LightChat")
            return "Invalid backup: not a LightChat backup — nothing was restored"
        if (j.optInt("backupVersion", VERSION) > VERSION)
            return "Invalid backup: from a newer app version — nothing was restored"
        val cfg = j.optJSONObject("config")
            ?: return "Invalid backup: no config section — nothing was restored"
        val provs = cfg.optJSONArray("providers")
            ?: return "Invalid backup: config has no providers list — nothing was restored"
        for (i in 0 until provs.length())
            if (provs.optJSONObject(i) == null)
                return "Invalid backup: provider entry " + (i + 1) + " is not an object — nothing was restored"
        val chats = j.optJSONArray("chats")
            ?: return "Invalid backup: no chats section — nothing was restored"
        for (i in 0 until chats.length())
            if (chats.optJSONObject(i) == null)
                return "Invalid backup: chat entry " + (i + 1) + " is not an object — nothing was restored"
        // P1-6, reconciled with the verified restore contract (TestMain38
        // 16a/16k): providers and chats are the REQUIRED sections — a backup
        // without them is not a restore, it is a wipe. settings/folders/
        // memories are OPTIONAL: an export that omits them must not erase the
        // live ones, so restore() carries the current state over instead (see
        // Store.fillMissingSections). Duplicate or blank ids still collide on
        // load; sane count caps refuse a garbage or hostile file before the
        // restore path can spend minutes or gigabytes on it.
        val caps = mapOf("providers" to 200, "folders" to 200, "memories" to 500,
            "chats" to 10_000)
        for (e in caps) {
            val arr = if (e.key == "chats") chats else cfg.optJSONArray(e.key) ?: continue
            if (arr.length() > e.value)
                return "Invalid backup: " + e.key + " section holds " + arr.length() +
                    " entries (cap " + e.value + ") — nothing was restored"
        }
        val ids = HashSet<String>()
        for (i in 0 until chats.length()) {
            val id = chats.optJSONObject(i)?.optString("id") ?: ""
            if (id.isBlank())
                return "Invalid backup: chat entry " + (i + 1) + " has no id — nothing was restored"
            if (!ids.add(id))
                return "Invalid backup: duplicate chat id in entry " + (i + 1) + " — nothing was restored"
        }
        // Muse residual A6 r2 (Dec 15): a BLANK provider id used to be
        // tolerated (the old contract pinned it) — it imported as an id-less
        // provider nobody could select or clean up. Blank ids are refused
        // like duplicates now.
        val pids = HashSet<String>()
        for (i in 0 until provs.length()) {
            val id = provs.optJSONObject(i)?.optString("id") ?: ""
            if (id.isBlank())
                return "Invalid backup: provider entry " + (i + 1) + " has no id — nothing was restored"
            if (!pids.add(id))
                return "Invalid backup: duplicate provider id in entry " + (i + 1) + " — nothing was restored"
        }
        // Muse residual A6 (Dec 15): everything below used to be trusted
        // blindly — a wrong-typed optional section passed, folder/memory
        // ids could duplicate, and the events/stats/log/message counts were
        // uncapped, so a hostile file sailed past validation into the
        // restore path. Every remaining section is type-checked when
        // present and capped.
        for (sec in listOf("settings", "stats", "modelParams")) {
            val v = cfg.opt(sec) ?: continue
            if (v !is JSONObject)
                return "Invalid backup: config." + sec + " is not an object — nothing was restored"
        }
        for (sec in listOf("folders", "memories", "events", "log")) {
            val v = cfg.opt(sec) ?: continue
            if (v !is JSONArray)
                return "Invalid backup: config." + sec + " is not an array — nothing was restored"
        }
        val evCap = 2000       // Store.EVENT_CAP
        val statsCap = 500
        val logCap = 1000
        val msgPerChatCap = 10_000
        val msgTotalCap = 100_000
        cfg.optJSONArray("events")?.let { ev ->
            if (ev.length() > evCap)
                return "Invalid backup: events holds " + ev.length() + " entries (cap " + evCap + ") — nothing was restored"
        }
        cfg.optJSONObject("stats")?.let { st ->
            if (st.length() > statsCap)
                return "Invalid backup: stats holds " + st.length() + " entries (cap " + statsCap + ") — nothing was restored"
        }
        cfg.optJSONArray("log")?.let { lg ->
            if (lg.length() > logCap)
                return "Invalid backup: log holds " + lg.length() + " entries (cap " + logCap + ") — nothing was restored"
        }
        for (sec in listOf("folders", "memories")) {
            val arr = cfg.optJSONArray(sec) ?: continue
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i)
                    ?: return "Invalid backup: " + sec + " entry " + (i + 1) + " is not an object — nothing was restored"
                val id = o.optString("id")
                // Muse residual A6 r2: a blank folder/memory id passed
                // validation; refused like a duplicate now.
                if (id.isBlank())
                    return "Invalid backup: " + sec + " entry " + (i + 1) + " has a blank id — nothing was restored"
                if (!seen.add(id))
                    return "Invalid backup: duplicate " + sec + " id in entry " + (i + 1) + " — nothing was restored"
            }
        }
        var msgTotal = 0
        for (i in 0 until chats.length()) {
            val c = chats.optJSONObject(i) ?: continue
            val ms = c.optJSONArray("messages")
            if (ms == null) {
                // Muse residual A6 r2: a chat whose "messages" is a STRING
                // (nested "messages":"x") used to pass validation as an
                // empty chat. Present-but-not-an-array is refused now.
                if (c.has("messages"))
                    return "Invalid backup: chat entry " + (i + 1) + " has a non-array \"messages\" — nothing was restored"
                continue
            }
            if (ms.length() > msgPerChatCap)
                return "Invalid backup: chat entry " + (i + 1) + " holds " + ms.length() +
                    " messages (cap " + msgPerChatCap + ") — nothing was restored"
            msgTotal += ms.length()
            if (msgTotal > msgTotalCap)
                return "Invalid backup: total messages exceed the " + msgTotalCap + " cap — nothing was restored"
        }
        return null
    }

    /** 6b: the export-side warning from the LAST build() call, for the caller
     *  to surface (null = nothing failed to decrypt). The backup format is
     *  unchanged — the warning travels through the caller, not the file. */
    @Volatile var lastExportWarning: String? = null

    /** Restores config (providers + settings + stats) and chats. Returns a
     *  summary line, or null when the file is not a LightChat backup.
     *  P1-5: the structure is validated BEFORE anything is overwritten, and
     *  the store files are replaced atomically (temp file + rename), so a bad
     *  or half-written backup can no longer brick the app on next launch. */
    fun restore(ctx: Context, text: String): String? {
        // P1-16: the whole structural check runs BEFORE anything is written.
        // A refusal returns its own clear error — the caller shows it and
        // skips the post-restore refresh — and the current data is untouched.
        // (null still means only "not a LightChat backup file".)
        val refused = validateBackup(text)
        if (refused != null) {
            Store.log("backup restore refused: " + refused)
            TraceLog.log("backup", refused)
            return refused
        }
        val j = JSONObject(text)
        val cfg = j.getJSONObject("config")
        val provs = cfg.getJSONArray("providers")
        val chats = j.getJSONArray("chats")
        // P0-3: quiesce pending saves and hold the store lock across the
        // whole restore. The old pre-write save() let a flush land between
        // the atomic writes and the reload, rewriting the OLD in-memory
        // state over the restored files (restore silently undone), and a
        // flush snapshotting mid-reload could write empty lists. reload()
        // ends with one normal save() of the restored state.
        // P0-4: the backup may carry plain keys (new exports) or "enc1:"
        // ciphertext from another device. Plain values are re-encrypted
        // before they touch disk; ciphertext that cannot be decrypted on
        // this device is reported in the result — never silently emptied.
        val broken = ArrayList<String>()
        prepareConfig(cfg, broken)
        // P1-6: sections the backup omits must not erase the live ones — an
        // older or minimal export without settings/folders/memories carries
        // the CURRENT values into the restored config (in their on-disk
        // encrypted form) instead of letting the wholesale write wipe them.
        // Recheck P2-3: secrets the fill could neither encrypt nor keep
        // from disk are named in the summary, never silently blanked.
        val fillBroken = Store.fillMissingSections(cfg)
        // P1-7: the two store files are written and fsynced to their tmp names
        // BEFORE either rename runs. Sequential rename-as-you-go left a
        // failure window where config.json was already new and chats.json old
        // — and the post-quiesce flush then wrote the OLD in-memory state over
        // the half-restored pair. Now: both tmps first, then both renames; on
        // any failure the disk pair (whatever actually landed) is reloaded so
        // memory and disk agree again.
        var restoreError: String? = null
        var tmpCfgRef: java.io.File? = null
        var tmpChatsRef: java.io.File? = null
        // Muse residual A7 r4 (Dec 15): the pre-restore snapshot is now a
        // FILE on disk (streamed copy), not a whole ByteArray in RAM — a
        // large live chats.json used to sit in memory twice over (snapshot
        // + the backup text) during every restore. Refs live out here so
        // every failure path can clean the snapshot files up.
        var preCfgRef: java.io.File? = null
        var preChatsRef: java.io.File? = null
        // Muse residual A7 r4: true once both renames landed — a failure
        // after that point (Store.reload throwing) must not claim
        // "nothing else was changed".
        var landed = false
        Store.withRestoreQuiesced {
            try {
                val tmpCfg = writeTmp(ctx, "config.json", cfg.toString()).also { tmpCfgRef = it }
                val tmpChats = writeTmp(ctx, "chats.json", chats.toString()).also { tmpChatsRef = it }
                // Muse residual A7 (Dec 15): the two renames stayed
                // sequential — a failure on the SECOND left config.json new
                // and chats.json old, and the catch's reload then made
                // memory agree with a HALF-RESTORED pair. Both live files
                // are snapshotted first; any rename failure rolls the pair
                // back to exactly what was on disk before, then reloads, so
                // "nothing else was changed" is literally true.
                val cfgF = File(ctx.filesDir, "config.json")
                val chatsF = File(ctx.filesDir, "chats.json")
                val preCfg: java.io.File?
                val preChats: java.io.File?
                try {
                    preCfg = snapshotLiveFile(cfgF).also { preCfgRef = it }
                    preChats = snapshotLiveFile(chatsF).also { preChatsRef = it }
                } catch (se: Exception) {
                    // Muse residual A7 r2: an unreadable live file aborts the
                    // restore BEFORE anything is written, with an honest line.
                    TraceLog.log("backup", "restore aborted: live store file unreadable: " + se.javaClass.simpleName)
                    throw IllegalStateException("the live store file could not be read for the pre-restore snapshot — nothing was changed", se)
                }
                try {
                    renameTmp(tmpCfg, cfgF)
                    renameTmp(tmpChats, chatsF)
                    landed = true
                } catch (re: Exception) {
                    // Muse residual A7 r2: the rollback's own failure used to
                    // be swallowed while the error still said "nothing else
                    // was changed" — a half-restored pair was adopted as if
                    // the restore had never started. The rollback failure now
                    // rides in the thrown message.
                    val rbFail = run {
                        // Muse residual A7 r3: the two rollbacks shared one try
                        // — a config rollback failure skipped the chats
                        // rollback entirely. Both run; every failure reports.
                        val errs = ArrayList<String>()
                        try { restoreLiveFile(cfgF, preCfg) } catch (e2: Exception) { errs.add("config: " + (e2.message ?: e2.javaClass.simpleName)) }
                        try { restoreLiveFile(chatsF, preChats) } catch (e2: Exception) { errs.add("chats: " + (e2.message ?: e2.javaClass.simpleName)) }
                        if (errs.isEmpty()) null else errs.joinToString("; ")
                    }
                    tmpCfg.delete(); tmpChats.delete()
                    if (rbFail != null)
                        throw IllegalStateException(
                            (re.message ?: re.javaClass.simpleName) +
                                " — AND the rollback failed (" + rbFail + "): the store files may be half-restored", re)
                    throw re
                }
                Store.reload(ctx)
                // Muse residual A7 r4: restore landed and reloaded — the
                // on-disk snapshots have served their purpose.
                try { preCfgRef?.delete() } catch (ce: Exception) {}
                try { preChatsRef?.delete() } catch (ce: Exception) {}
            } catch (e: Exception) {
                // Muse residual A7 r3 (Dec 15): an abort used to leave the
                // staged tmps behind (the snapshot-abort path skipped the
                // deletes entirely) — every failure path now cleans up what
                // was staged (delete on a renamed path is a harmless no-op).
                try { tmpCfgRef?.delete() } catch (ce: Exception) {}
                try { tmpChatsRef?.delete() } catch (ce: Exception) {}
                try { preCfgRef?.delete() } catch (ce: Exception) {}
                try { preChatsRef?.delete() } catch (ce: Exception) {}
                TraceLog.log("backup", "restore file write FAILED: " +
                    e.javaClass.simpleName + ": " + (e.message ?: ""))
                try { Store.reload(ctx) } catch (e2: Exception) {}
                // Muse residual A7 r2: the "nothing else was changed" tail is
                // dropped when the message already reports a failed rollback.
                // Muse residual A7 r4: it is also dropped when both renames
                // LANDED and only the reload failed — the restored files
                // are on disk and the user must hear exactly that.
                val em = e.message ?: e.javaClass.simpleName
                restoreError = "Restore failed while writing the store files (" + em + ")" +
                    when {
                        em.contains("rollback failed") -> ""
                        landed -> " — the restored files ARE on disk but reloading them failed; restart the app"
                        else -> " — nothing else was changed"
                    }
            }
        }
        restoreError?.let { return it }
        // Muse follow-up (22:03 gap list): newer backups CARRY attachment
        // files — write them into the attachments dir before the prune pass,
        // so their refs survive on a fresh device. Older backups have no
        // atts section and restore exactly as before.
        var attNote = ""
        try {
            val (wrote, attSkipped) = restoreAttFiles(j, Attachments.dir(ctx))
            if (wrote > 0) {
                attNote = " — " + wrote + " attachment file(s) restored"
                Store.log("backup restore: wrote " + wrote + " attachment file(s) from the backup")
            }
            // Muse regression (group-5): entries the restore could not take
            // are user-visible, not silent — the summary names them, and the
            // prune pass below reports the refs they left without a file.
            if (attSkipped > 0) {
                attNote += (if (attNote.isEmpty()) " — " else ", ") + attSkipped +
                    " backup attachment file(s) not restorable (over budget, corrupt or hostile)"
                Store.log("backup restore: " + attSkipped + " attachment file(s) skipped")
            }
        } catch (e: Exception) {
            TraceLog.log("backup", "attachment restore failed: " + e.javaClass.simpleName)
        }
        // P2-A: refs whose file is STILL not on this device (older backups,
        // or files that were skipped over the export budget) are pruned, and
        // the state is saved.
        var prunedNote = ""
        try {
            val pruned = Store.pruneMissingAttachments()
            if (pruned > 0) {
                Store.save()
                Store.log("backup restore: dropped " + pruned +
                    " attachment refs whose files are not on this device")
                // batch-4 (item 5): the dropped refs reach the USER-VISIBLE
                // summary too, not only the log.
                prunedNote = " — " + pruned + " attachment ref(s) dropped (their files were not on this device)"
            }
        } catch (e: Exception) {
            TraceLog.log("backup", "attachment prune failed: " + e.javaClass.simpleName)
        }
        // P1-14: a running LAN server kept serving the PRE-restore settings —
        // a TLS-on restore left an HTTP listener up, and a new unified or
        // client key only took effect after a manual restart. Restart it so
        // the restored settings actually serve; stop() closes the tracked
        // in-flight sockets first.
        try {
            if (LanServer.isRunning()) { LanServer.stop(); LanServer.start() }
        } catch (e: Exception) {
            TraceLog.log("backup", "lan restart after restore failed: " + e.javaClass.simpleName)
        }
        // Muse residual A6 r3 (Dec 15): the summary counted the RAW backup
        // array lengths — entries the loader rejected counted as restored.
        // The store just reloaded above: count what actually loaded.
        val n = try { Store.providers.size } catch (e: Exception) { try { provs.length() } catch (e2: Exception) { 0 } }
        val c = try { Store.chats.size } catch (e: Exception) { try { chats.length() } catch (e2: Exception) { 0 } }
        val warn = if (broken.isEmpty()) "" else
            " — WARNING: " + broken.size + " key(s) could not be decrypted on this device " +
            "(backed up on another device): " + broken.joinToString(", ") +
            "; those keys restored empty — re-enter them in Providers"
        val fillWarn = if (fillBroken.isEmpty()) "" else
            " — WARNING: " + fillBroken.size + " live key(s) could not be " +
            "re-encrypted during the restore and restored empty: " +
            fillBroken.joinToString(", ") + " — re-enter them"
        return "Restored $n providers, $c chats$warn$fillWarn$prunedNote$attNote"
    }

    /** 6b: export-side decryption now touches ONLY the known key fields — the
     *  exact set prepareConfig() re-encrypts on import (provider keys[] and
     *  apiKey, settings unifiedKey + the 4 search keys, memory key). The old
     *  blanket walk decrypted every string that merely STARTED with "enc1:",
     *  silently destroying a system prompt, a memory text or a custom header
     *  that happened to carry that prefix. Returns the owners whose decryption
     *  failed on this device; the caller warns instead of failing silently. */
    internal fun decryptKeyFields(cfg: JSONObject): List<String> {
        val broken = ArrayList<String>()
        val provs = cfg.optJSONArray("providers")
        if (provs != null) for (i in 0 until provs.length()) {
            val po = provs.optJSONObject(i) ?: continue
            val name = po.optString("name").ifBlank { "provider " + (i + 1) }
            val ka = po.optJSONArray("keys")
            if (ka != null) for (k in 0 until ka.length())
                ka.put(k, dec(ka.optString(k), name, broken))
            val ak = po.optString("apiKey")
            if (ak.isNotEmpty()) po.put("apiKey", dec(ak, name, broken))
        }
        val st = cfg.optJSONObject("settings")
        if (st != null) for (fld in listOf("unifiedKey", "searchBraveKey",
            "searchTavilyKey", "searchSerperKey", "searchExaKey")) {
            val v = st.optString(fld)
            if (v.isNotEmpty()) st.put(fld, dec(v, "settings · " + fld, broken))
        }
        val mems = cfg.optJSONArray("memories")
        if (mems != null) for (i in 0 until mems.length()) {
            val mo = mems.optJSONObject(i) ?: continue
            val v = mo.optString("key")
            if (v.isNotEmpty()) mo.put("key", dec(v, "memory key", broken))
        }
        // P1-5: the LAN per-client keys ride in settings.clientKeys[].key —
        // the old walks skipped them, so a cross-device restore left every
        // client key silently dead. Same treatment, owner name included.
        // P2-C: provider customHeaders are KeyVault-encrypted at rest like
        // keys; export decrypts them so a cross-device restore re-encrypts
        // them for the new device instead of silently dying as foreign
        // ciphertext on the first save.
        customHeaderWalk(cfg) { v, owner -> dec(v, owner, broken) }
        clientKeyWalk(cfg) { v, owner -> dec(v, owner, broken) }
        // P2 fork-only: the MCP auth header is exported decrypted too, so a
        // cross-device restore re-encrypts it for the new device instead of
        // carrying this device's ciphertext as foreign.
        mcpHeaderWalk(cfg) { v, owner -> dec(v, owner, broken) }
        return broken
    }

    /** P2 fork-only: walks settings.mcpServers[] and applies `op` to each
     *  server's encrypted auth header, named after the server. Shared by the
     *  export-decrypt and import-rekey walks so neither can drift again
     *  (the old import walk read cfg.mcpServers and never fired). */
    private inline fun mcpHeaderWalk(cfg: JSONObject, op: (String, String) -> String) {
        val ms = cfg.optJSONObject("settings")?.optJSONArray("mcpServers") ?: return
        for (i in 0 until ms.length()) {
            val mo = ms.optJSONObject(i) ?: continue
            val owner = "MCP server " + mo.optString("name").ifBlank { (i + 1).toString() }
            val v = mo.optString("headerValue")
            if (v.isNotEmpty()) mo.put("headerValue", op(v, owner))
        }
    }

    /** P1-5: walks settings.clientKeys[] and applies `op` to each entry's
     *  encrypted key, naming the owner after the key's label. Shared by the
     *  export-decrypt and import-rekey walks so neither can drift again. */
    private inline fun clientKeyWalk(cfg: JSONObject, op: (String, String) -> String) {
        val cks = cfg.optJSONObject("settings")?.optJSONArray("clientKeys") ?: return
        for (i in 0 until cks.length()) {
            val ko = cks.optJSONObject(i) ?: continue
            val owner = "client key " + ko.optString("name").ifBlank { (i + 1).toString() }
            val v = ko.optString("key")
            if (v.isNotEmpty()) ko.put("key", op(v, owner))
        }
    }

    /** 6b: decrypt one key field for export. A value that fails to decrypt on
     *  this device is LEFT AS CIPHERTEXT (the old code silently emptied it) —
     *  the owner joins the warning list, and prepareConfig() on the importing
     *  device reports it broken the same way. */
    // Recheck P2-4 (Dec 16): a real plaintext key can itself start with
    // "enc1:" — exported decrypted, rekey() on import mistook it for
    // ciphertext, the decrypt failed, and the key restored empty
    // (warned, but lost). Export now escapes such a plaintext (and one
    // starting with the escape marker itself) behind PLAIN_MARKER;
    // import strips exactly one marker and force-encrypts the literal.
    // A pre-marker backup carrying a plaintext "enc1:..." key is still
    // indistinguishable from foreign ciphertext and keeps the old
    // warned-empty behaviour — nothing on the wire can tell them apart.
    private val PLAIN_MARKER = "enc1plain:"

    private fun dec(v: String, owner: String, broken: MutableList<String>): String {
        if (!KeyVault.isEncrypted(v)) return v
        val plain = KeyVault.decrypt(v)
        if (plain.isEmpty()) {
            if (!broken.contains(owner)) broken.add(owner)
            return v
        }
        return if (plain.startsWith("enc1:") || plain.startsWith(PLAIN_MARKER))
            PLAIN_MARKER + plain else plain
    }


    /** P2-C: walks every provider's settings-side customHeaders object and
     *  applies `op` to each encrypted header value, named after the provider
     *  and the header key. Shared by the export-decrypt and import-rekey
     *  walks so neither can drift again (the earlier backup walks skipped
     *  customHeaders entirely, so a cross-device restore silently lost them). */
    private inline fun customHeaderWalk(cfg: JSONObject, op: (String, String) -> String) {
        val provs = cfg.optJSONArray("providers") ?: return
        for (i in 0 until provs.length()) {
            val po = provs.optJSONObject(i) ?: continue
            val name = po.optString("name").ifBlank { "provider " + (i + 1) }
            val ch = po.optJSONObject("customHeaders") ?: continue
            val keys = ch.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = ch.optString(k)
                if (v.isNotEmpty()) ch.put(k, op(v, name + " · header " + k))
            }
        }
    }
    /** P0-4: normalise every key field in a restored config. Plain values
     *  (new portable exports) are re-encrypted before they touch disk, so
     *  config.json never holds plaintext keys; "enc1:" values that fail to
     *  decrypt on this device become empty and the owner is reported. */
    internal fun prepareConfig(cfg: JSONObject, broken: MutableList<String>) {
        val provs = cfg.optJSONArray("providers")
        if (provs != null) for (i in 0 until provs.length()) {
            val po = provs.optJSONObject(i) ?: continue
            val name = po.optString("name").ifBlank { "provider " + (i + 1) }
            val ka = po.optJSONArray("keys")
            if (ka != null) for (k in 0 until ka.length())
                ka.put(k, rekey(ka.optString(k), name, broken))
            val ak = po.optString("apiKey")
            if (ak.isNotEmpty()) po.put("apiKey", rekey(ak, name, broken))
        }
        val st = cfg.optJSONObject("settings")
        if (st != null) for (f in listOf("unifiedKey", "searchBraveKey",
            "searchTavilyKey", "searchSerperKey", "searchExaKey")) {
            val v = st.optString(f)
            if (v.isNotEmpty()) st.put(f, rekey(v, "settings · " + f, broken))
        }
        val mems = cfg.optJSONArray("memories")
        if (mems != null) for (i in 0 until mems.length()) {
            val mo = mems.optJSONObject(i) ?: continue
            val v = mo.optString("key")
            if (v.isNotEmpty()) mo.put("key", rekey(v, "memory key", broken))
        }
        // P1-5: client keys re-encrypted on import too.
        customHeaderWalk(cfg) { v, owner -> rekey(v, owner, broken) }
        clientKeyWalk(cfg) { v, owner -> rekey(v, owner, broken) }
        // P2 fork-only: an MCP server's auth header is a KeyVault-encrypted
        // field like every other key — on import it is re-encrypted for THIS
        // device, and a ciphertext another device's key cannot open joins the
        // broken list instead of silently vanishing on the first save.
        mcpHeaderWalk(cfg) { v, owner -> rekey(v, owner, broken) }
    }

    private fun rekey(v: String, owner: String, broken: MutableList<String>): String {
        // Recheck P2-4: an escaped plaintext literal (see dec) — strip
        // one marker and encrypt the literal itself. encryptLiteral,
        // not encryptRes: the literal may start with "enc1:" and even
        // parse as valid ciphertext, and the idempotent passthrough
        // would store it as ciphertext for a DIFFERENT plaintext.
        if (v.startsWith(PLAIN_MARKER)) {
            val literal = v.substring(PLAIN_MARKER.length)
            if (literal.isBlank()) return literal
            return when (val r = KeyVault.encryptLiteral(literal)) {
                is VaultRes.Ok -> r.value
                VaultRes.Fail -> {
                    if (!broken.contains(owner)) broken.add(owner)
                    ""
                }
            }
        }
        // P1-8: encrypt() returns "" on failure — the old call dropped a
        // plaintext key into "" and the restore still reported success, so a
        // portable backup restored on a device without a working keystore
        // silently emptied every key. Failures now join the broken list and
        // the summary warns by owner.
        if (!KeyVault.isEncrypted(v)) {
            if (v.isBlank()) return v
            return when (val r = KeyVault.encryptRes(v)) {
                is VaultRes.Ok -> r.value
                VaultRes.Fail -> {
                    if (!broken.contains(owner)) broken.add(owner)
                    ""
                }
            }
        }
        val plain = KeyVault.decrypt(v)
        if (plain.isEmpty()) {
            if (!broken.contains(owner)) broken.add(owner)
            return ""
        }
        // 6b: an encrypt failure is reported like a decrypt failure — the old
        // code returned "" without joining the broken list, so the owner never
        // heard that their key was dropped.
        val enc = KeyVault.encrypt(plain)
        if (enc.isEmpty()) {
            if (!broken.contains(owner)) broken.add(owner)
            return ""
        }
        return enc
    }

    /** P1-7: write one store file to a unique tmp name, fsynced, ready to
     *  rename — both halves of the restore pair exist on disk before either
     *  live file is touched. */
    private fun writeTmp(ctx: Context, name: String, text: String): File {
        val tmp = File(ctx.filesDir, name + ".restore." + System.nanoTime())
        java.io.FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            try { out.fd.sync() } catch (se: Exception) {}
        }
        return tmp
    }

    /** P1-7: put the tmp over the live file; falls back to copy-over like
     *  Store's atomicWrite so the target is never deleted first. */
    /** Muse residual A7 r4 (Dec 15): streamed file-to-file copy + fsync.
     *  The rollback snapshot used to be the whole live file as a ByteArray
     *  in RAM, unbounded for a large chats.json on top of the backup text
     *  already in memory. 64 KB at a time, whatever the file size. */
    private fun copyStreamSync(src: File, dst: File) {
        java.io.FileInputStream(src).use { ins ->
            java.io.FileOutputStream(dst).use { out ->
                val buf = ByteArray(65_536)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
                try { out.fd.sync() } catch (se: Exception) {}
            }
        }
    }

    /** Muse residual A7 (Dec 15): byte-exact snapshot of a live store file
     *  (null = the file does not exist, e.g. a first restore on a fresh
     *  install). A7 r4: the snapshot is a streamed copy in a sibling file,
     *  never the whole contents in RAM. Internal so the JVM suite can pin
     *  the round-trip. */
    internal fun snapshotLive(ctx: Context, name: String): File? =
        snapshotLiveFile(File(ctx.filesDir, name))

    /** Muse residual A7 r2 (Dec 15): a live file that EXISTS but cannot be
     *  read no longer reports "missing" — the old catch-then-null made the
     *  rollback DELETE a file it merely could not read. The read failure now
     *  propagates: restore() refuses before touching anything. A7 r4: a
     *  failed copy deletes its partial snapshot before rethrowing. */
    internal fun snapshotLiveFile(f: File): File? {
        if (!f.exists()) return null
        val snap = File(f.parentFile, f.name + ".pre-restore." + System.nanoTime())
        try {
            copyStreamSync(f, snap)
        } catch (e: Exception) {
            try { snap.delete() } catch (e2: Exception) {}
            throw e
        }
        return snap
    }

    /** Muse residual A7: put the snapshot back (rename, like every store
     *  write); a file that did not exist before is deleted again.
     *  Internal for the same test. */
    internal fun restoreLive(ctx: Context, name: String, snap: File?) =
        restoreLiveFile(File(ctx.filesDir, name), snap)

    /** Muse residual A7, testable core (plain files, no Context needed).
     *  A7 r4: the snapshot file is renamed over the live file (streamed
     *  copy via a tmp only when the rename refuses); a previously-absent
     *  file whose delete FAILS now throws instead of reporting a rollback
     *  success while the new file stays behind. */
    internal fun restoreLiveFile(f: File, snap: File?) {
        if (snap == null) {
            if (f.exists() && !f.delete() && f.exists())
                throw java.io.IOException("rollback could not delete " + f.name)
            return
        }
        if (snap.renameTo(f)) return
        val tmp = File(f.parentFile, f.name + ".rollback." + System.nanoTime())
        try {
            copyStreamSync(snap, tmp)
            if (!tmp.renameTo(f)) copyStreamSync(tmp, f)
        } finally {
            try { tmp.delete() } catch (e: Exception) {}
        }
        try { snap.delete() } catch (e: Exception) {}
    }

    private fun renameTmp(tmp: File, dst: File) {
        if (!tmp.renameTo(dst)) {
            try {
                tmp.inputStream().use { ins -> dst.outputStream().use { ins.copyTo(it) } }
                tmp.delete()
            } catch (e: Exception) {
                try { tmp.delete() } catch (e2: Exception) {}
                throw e
            }
        }
    }

    /** P1-5: write to a temp file and rename — the live store file is never
     *  seen half-written. */
    private fun atomicWrite(ctx: Context, name: String, text: String) {
        val tmp = File(ctx.filesDir, name + ".tmp")
        val dst = File(ctx.filesDir, name)
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(dst)) {
                // P2-13: no delete-first — a crash between the delete and
                // the rename used to leave NO file at all. Copy over the
                // live file instead (same policy as Store's P2-5 fix).
                tmp.inputStream().use { ins -> dst.outputStream().use { ins.copyTo(it) } }
                tmp.delete()
            }
        } catch (e: Exception) {
            try { tmp.delete() } catch (e2: Exception) {}
            dst.writeText(text)
        }
    }
}
