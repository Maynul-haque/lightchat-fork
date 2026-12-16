package bd.desertfox.lightchat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object Store {
    private fun applyThemeOnLoad(ctx: Context) {
        try { Ui.applyTheme(settings.theme, ctx) } catch (_: Exception) {}
    }

    val providers = ArrayList<Provider>()

    /** P1-33: an iteration-safe snapshot for network threads — Router walks
     *  the provider list from chat + LAN threads while the UI adds/deletes. */
    /** P1-33: deep=true hands back copies — a walk that races a UI edit can
     *  no longer watch a provider's fields change mid-iteration. Writes (the
     *  daily reset) stay on the live list under the lock. */
    fun providersSnapshot(deep: Boolean = false): List<Provider> = synchronized(providers) {
        if (deep) providers.map { it.deepCopy() } else providers.toList()
    }
    val chats = ArrayList<Conversation>() // newest first
    val folders = ArrayList<Folder>()
    // Wishlist item 10: persistent memory. Newest last; rides in config.json.
    val memories = ArrayList<MemKit.Entry>()
    // Wishlist item 3: per-model generation parameters ("providerId:model" ->
    // temperature / max_tokens), empty unless the user set them on a model.
    val modelParams = LinkedHashMap<String, ModelParams.Params>()
    var settings = Settings("You are a helpful assistant.", "", "")
    /** v0.9.0: per-provider routing stats, keyed by provider id. */
    val stats = ConcurrentHashMap<String, Stats>()
    /** v1.3.12 screenshot §10.5: rolling per-request event log for the
     *  analytics screen (per-model table, time ranges, failures). */
    val events = ArrayList<UsageEvent>()
    const val EVENT_CAP = 2000

    /** Record one model request. Called from network threads — synchronize. */
    fun logUsage(ts: Long, providerId: String, model: String, ok: Boolean,
                 tokens: Int, latMs: Long, err: String = "") {
        synchronized(events) {
            // P2-10 (recheck part 3): persisted error text is redacted
            // at this door too.
            val safeErr = TraceLog.redact(err)
            events.add(UsageEvent(ts, providerId, model, ok, tokens, latMs,
                if (safeErr.length > 120) safeErr.substring(0, 120) else safeErr))
            // P1-6: removeAt(0) per event is O(n^2) — a config that parsed in
            // far over the cap (an oversized or hostile backup) spent minutes
            // trimming. One subList clear is a single O(n) pass.
            if (events.size > EVENT_CAP) events.subList(0, events.size - EVENT_CAP).clear()
        }
    }
    val logLines = ArrayList<String>()

    private var appCtx: Context? = null
    /** Wishlist item 8: read-only app context for TlsKit's cert storage. */
    fun appContext(): Context? = appCtx
    private val saveExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "lc-save").apply { isDaemon = true }
    }
    private val lock = Any()
    private var saveScheduled = false
    private var lastSaveMs = 0L
    private const val SAVE_DEBOUNCE_MS = 2000L
    private const val LOG_CAP = 200
    private var seeded = false
    private var loaded = false
    // Muse A10-r4 (Dec 15): false until the first load() has fully finished —
    // the vault-heal re-read must not run mid-boot (a heal firing while
    // applyConfigJson is still walking the same collections would corrupt
    // them). checkVaultLoad re-wires the heal callback, so a heal consumed
    // during boot re-fires on the next successful decrypt.
    @Volatile internal var bootLoadDone = false
    // P2-5: the log array persists on its own debounce, not the store's.
    private var logScheduled = false
    private const val LOG_SAVE_DEBOUNCE_MS = 10_000L
    // P0-2: set when a file failed to parse; saveNow() must never overwrite it.
    private var configLoadFailed = false
    // A10: once a re-entered key unlocks the vault-locked merge save
    // (buildConfigJson), later edits/deletions in the same session keep
    // saving too. Reset wherever the load-failed flag itself resets.
    @Volatile private var configReentryUnlocked = false
    // Recheck P2-2 (Dec 16): what the vault-locked load actually put in
    // memory (provider / client-key / MCP-server ids, custom-header
    // names per provider). An entry present here but ABSENT from the
    // pre-heal snapshot was explicitly deleted while vault-locked — the
    // heal re-read used to resurrect it whole from the file, and the
    // merge save copied a deleted header's ciphertext back. Slot values
    // that read blank under the lock (a cleared settings/client/MCP
    // secret) stay indistinguishable from untouched and keep the
    // fail-safe preserve; whole-entry and header-row deletions are the
    // explicit ones the UI can actually perform on blanked state.
    @Volatile private var lockedBaselineProvIds: Set<String> = emptySet()
    @Volatile private var lockedBaselineHeaders: Map<String, Set<String>> = emptyMap()
    @Volatile private var lockedBaselineClientIds: Set<String> = emptySet()
    @Volatile private var lockedBaselineMcpIds: Set<String> = emptySet()

    /** Recheck P2-2: snapshot the locked-load baseline (see above). */
    internal fun captureLockedBaseline() {
        synchronized(providers) {
            lockedBaselineProvIds = providers.map { it.id }.toSet()
            lockedBaselineHeaders = providers.associate {
                it.id to synchronized(it) { it.customHeaders.keys.toSet() }
            }
        }
        lockedBaselineClientIds = settings.clientKeys.map { it.id }.toSet()
        lockedBaselineMcpIds = settings.mcpServers.map { it.id }.toSet()
    }

    private fun clearLockedBaseline() {
        lockedBaselineProvIds = emptySet()
        lockedBaselineHeaders = emptyMap()
        lockedBaselineClientIds = emptySet()
        lockedBaselineMcpIds = emptySet()
    }

    /** Recheck P2-2: after a heal re-read applied the file state (and
     *  mergeReenteredAfterHeal merged re-entered secrets back), re-apply
     *  the deletions the user made while vault-locked: baseline entries
     *  missing from the pre-heal snapshot stay deleted instead of
     *  resurrecting from the file. Returns true when anything was
     *  removed (caller persists). */
    internal fun applyLockedDeletions(snapProv: List<Provider>,
                                      snapSettings: Settings): Boolean {
        if (lockedBaselineProvIds.isEmpty() &&
            lockedBaselineClientIds.isEmpty() &&
            lockedBaselineMcpIds.isEmpty()) return false
        var changed = false
        val snapProvIds = snapProv.map { it.id }.toSet()
        synchronized(lock) {
            synchronized(providers) {
                val it = providers.iterator()
                while (it.hasNext()) {
                    val pr = it.next()
                    if (pr.id in lockedBaselineProvIds && pr.id !in snapProvIds) {
                        it.remove(); changed = true
                    }
                }
                for (sp in snapProv) {
                    val base = lockedBaselineHeaders[sp.id] ?: continue
                    val deleted = base - synchronized(sp) {
                        sp.customHeaders.keys.toSet() }
                    if (deleted.isEmpty()) continue
                    val live = providers.firstOrNull { it.id == sp.id }
                        ?: continue
                    live.edit {
                        for (name in deleted)
                            if (customHeaders.remove(name) != null)
                                changed = true
                    }
                }
            }
            val snapClientIds = snapSettings.clientKeys.map { it.id }.toSet()
            val cit = settings.clientKeys.iterator()
            while (cit.hasNext()) {
                val k = cit.next()
                if (k.id in lockedBaselineClientIds && k.id !in snapClientIds) {
                    cit.remove(); changed = true
                }
            }
            val snapMcpIds = snapSettings.mcpServers.map { it.id }.toSet()
            val mit = settings.mcpServers.iterator()
            while (mit.hasNext()) {
                val m = mit.next()
                if (m.id in lockedBaselineMcpIds && m.id !in snapMcpIds) {
                    mit.remove(); changed = true
                }
            }
        }
        return changed
    }

    // P2-11 (recheck part 3): providers deleted while vault-locked.
    // The heal re-read applies the file state wholesale, so without
    // this record a deletion made while locked was resurrected by
    // the heal, keys included. mergeReenteredAfterHeal removes
    // these ids again and clears the set.
    internal val deletedWhileLocked = java.util.Collections.synchronizedSet(HashSet<String>())
    internal fun noteProviderDeleted(id: String) {
        if (configLoadFailed && id.isNotEmpty()) deletedWhileLocked.add(id)
    }
    @Volatile private var loadCtx: Context? = null
    private var chatsLoadFailed = false

    fun load(ctx: Context) {
        loadCtx = ctx
        applyThemeOnLoad(ctx)
        if (loaded) return
        loaded = true
        appCtx = ctx.applicationContext
        KeyVault.init() // P0-2: vault must exist before Settings/Provider keys load
        TraceLog.init(ctx)
        TraceLog.log("store", "load start")
        Attachments.init(ctx)
        CatalogSync.boot(ctx)
        val cf = File(ctx.filesDir, "config.json")
        var cfgSkipped = 0
        val cfgPick = loadText(cf, fileLooksEmpty(File(ctx.filesDir, "chats.json")))
        if (cfgPick.text != null) {
            if (cfgPick.recovered) {
                if (cfgPick.liveCorrupt) {
                    // keep the broken file for diagnosis, never silently drop it
                    try { cf.copyTo(File(cf.parentFile, cf.name + ".bad"), overwrite = true) } catch (e: Exception) {}
                }
                TraceLog.log("store", "config.json " +
                    (if (cfgPick.liveCorrupt) "corrupt" else "lost or empty") +
                    " — recovered from config.json.bak")
            } else {
                // P2-5: the .bak copy is made BEFORE the end-of-load save — entries
                // skipped as corrupt are dropped by that save, so the untouched
                // original must already be safe on disk.
                backupFile(cf)
            }
            try {
                // P0-1: a decrypt failure here means the device lost the
                // keystore — the key values read back as "" and would
                // otherwise be persisted as empty by the end-of-load save.
                // Flag it so that save keeps the ciphertext untouched.
                val decFails0 = KeyVault.decryptFails.get()
                cfgSkipped = applyConfigJson(JSONObject(cfgPick.text))
                checkVaultLoad(decFails0)
            } catch (e: Exception) {
                // Whole file unreadable: keep providers empty in memory, but
                // never let a later save overwrite the (possibly recoverable) file.
                configLoadFailed = true
                Store.log("config.json corrupt — kept as-is, not overwriting ("
                    + (e.message ?: e.javaClass.simpleName) + ")")
            }
        } else if (cfgPick.liveCorrupt) {
            // P0-3: corrupt live with no usable .bak — the file's bytes stay
            // EXACTLY as they are (kept as .bad for diagnosis) and the
            // load-failed flag blocks every config write; a fresh install
            // (no live file at all) still saves normally.
            configLoadFailed = true
            try { cf.copyTo(File(cf.parentFile, cf.name + ".bad"), overwrite = true) } catch (e: Exception) {}
            TraceLog.log("store", "config.json corrupt with no usable .bak — kept as-is, not overwriting")
        }
        val hf = File(ctx.filesDir, "chats.json")
        var chatSkipped = 0
        val chatPick = loadText(hf, providers.isEmpty() && folders.isEmpty() && memories.isEmpty())
        if (chatPick.text != null) {
            if (chatPick.recovered) {
                if (chatPick.liveCorrupt) {
                    try { hf.copyTo(File(hf.parentFile, hf.name + ".bad"), overwrite = true) } catch (e: Exception) {}
                }
                TraceLog.log("store", "chats.json " +
                    (if (chatPick.liveCorrupt) "corrupt" else "lost or empty") +
                    " — recovered from chats.json.bak")
            } else {
                backupFile(hf)  // P2-5: same pre-parse .bak rule as config.json
            }
            try {
                chatSkipped = applyChatsJson(JSONArray(chatPick.text))
            } catch (e: Exception) {
                chatsLoadFailed = true
                Store.log("chats.json corrupt — kept as-is, not overwriting ("
                    + (e.message ?: e.javaClass.simpleName) + ")")
            }
        } else if (chatPick.liveCorrupt) {
            // P0-3: same as config.json — a corrupt chats.json with no
            // usable .bak is never overwritten with the empty in-memory
            // state; its bytes stay as .bad until a reload or restore.
            chatsLoadFailed = true
            try { hf.copyTo(File(hf.parentFile, hf.name + ".bad"), overwrite = true) } catch (e: Exception) {}
            TraceLog.log("store", "chats.json corrupt with no usable .bak — kept as-is, not overwriting")
        }
        // P2-5: say in the log exactly what was skipped; the pre-parse .bak
        // above is the recovery copy (rotation unchanged, one .bak per file).
        if (cfgSkipped > 0)
            Store.log("config: skipped " + cfgSkipped + " corrupt entries — original kept as config.json.bak")
        if (chatSkipped > 0)
            Store.log("chats: skipped " + chatSkipped + " corrupt entries — original kept as chats.json.bak")
        // Cleanup for the pre-0.1.3 reload bug: load() had no one-time guard, so
        // every screen open re-read the files and appended every provider/chat again.
        run {
            val seenIds = HashSet<String>()
            val it = providers.iterator()
            while (it.hasNext()) {
                val pr = it.next()
                // P2-5: only a true duplicate (same id) collapses now — the
                // old name|url|keys|models key also dropped a deliberately
                // duplicated provider that differed only by its id.
                if (!seenIds.add(pr.id)) it.remove()
            }
            val seenChats = HashSet<String>()
            val itc = chats.iterator()
            while (itc.hasNext()) if (!seenChats.add(itc.next().id)) itc.remove()
            val seenFolders = HashSet<String>()
            val itf = folders.iterator()
            while (itf.hasNext()) {
                val f = itf.next()
                if (f.id.isEmpty() || !seenFolders.add(f.id)) itf.remove()
            }
            // Wishlist item 10: dedupe + cap memories (same hygiene as folders).
            val seenMem = HashSet<String>()
            val itm = memories.iterator()
            while (itm.hasNext()) if (!seenMem.add(itm.next().text)) itm.remove()
            while (memories.size > MemKit.MAX_ENTRIES) memories.removeAt(0)
            // Chats pointing at a folder that no longer exists become unfiled.
            val folderIds = folders.map { it.id }.toSet()
            for (c in chats) if (c.folderId.isNotEmpty() && c.folderId !in folderIds) c.folderId = ""
        }
        // Recheck P2-7 (Dec 16): the persisted log comes from the SAME
        // text the config state was picked from — when state recovered
        // from config.json.bak (live corrupt/missing), reading the log
        // from the live file dropped the .bak's log and the next save
        // wrote the during-load-only log over it.
        mergePersistedLog(cfgLogArray(cfgPick.text))
        installCrashHandler()
        if (!seeded) {
            seeded = true
            // v1.2.2: fresh installs seed NO providers. On upgrade, drop the
            // old default LLM Router stub (only the seeded placeholder key "x"
            // matches, so a real LLM Router entry the user added survives).
            synchronized(providers) { providers.removeAll {
                it.name == "LLM Router" && it.apiKey == "x" &&
                    it.baseUrl == "http://127.0.0.1:8790/v1"
            } }
        }
        // P1-4: migrate the legacy name-keyed dead-model registry onto
        // provider ids now that providers and settings are both loaded.
        Router.migrateDeadModels()
        TraceLog.log("store", "load done providers=" + providers.size + " chats=" + chats.size)
        // Muse A10-r4: the boot load is complete — the vault-heal re-read may run from here on.
        bootLoadDone = true
        save()
    }

    fun save() {
        // P1-3: the dirty flags are set UNDER the store lock. flushNow
        // snapshots and consumes the flags inside one lock hold, so a save
        // whose mutation landed after the snapshot can only set the flag
        // after the consuming clear — it then schedules its own flush and
        // the change reaches disk. Unlocked, a save landing between the
        // snapshot and the clear was clobbered and lost until some later
        // save.
        // R1 (Muse, Dec 15): capture the save epoch in the SAME lock hold
        // as the dirty-set — scheduleSave() runs outside the lock, and a
        // wipe quiesce starting in between must invalidate this schedule,
        // or its flush writes pre-wipe state back over the wiped disk.
        val epoch = synchronized(lock) { configDirty = true; chatsDirty = true; saveEpoch }
        scheduleSave(epoch)
        maybeProbeVaultHeal()
    }

    /** P2-1: chat-only save. Message appends during streaming are the hottest
     *  write path; config.json (providers/folders/stats) is untouched by them,
     *  so only chats.json gets rewritten. Both files still go out on the next
     *  plain save(), and the tmp-file + rename atomicity is unchanged. */
    fun saveChats() {
        val epoch = synchronized(lock) { chatsDirty = true; saveEpoch }   // P1-3 + R1: same lock rule as save()
        scheduleSave(epoch)
        maybeProbeVaultHeal()
    }

    /** Wishlist item 10: memory-only save. Memory writes are rare (a few per
     *  reply at most), so marking config.json dirty and debouncing is enough. */
    fun saveMemory() {
        val epoch = synchronized(lock) { configDirty = true; saveEpoch }   // P1-3 + R1: same lock rule as save()
        scheduleSave(epoch)
        maybeProbeVaultHeal()
    }

    /** Wishlist item 10: add a memory (trim, cap length, dedupe by exact
     *  text). Returns the new entry, or null when it was blank or a duplicate
     *  (a duplicate is touched instead, so the caller stays quiet). */
    fun addMemory(text0: String): MemKit.Entry? {
        val text = text0.trim().take(MemKit.MAX_ENTRY_CHARS)
        if (text.isEmpty()) return null
        val now = System.currentTimeMillis()
        for (m in memories) if (m.text == text) { m.updatedAt = now; saveMemory(); return null }
        if (memories.size >= MemKit.MAX_ENTRIES) memories.removeAt(0)
        val e = MemKit.Entry(UUID.randomUUID().toString(), text, now, now)
        memories.add(e)
        saveMemory()
        return e
    }

    /** Wishlist item 10: edit a memory from MemoryActivity; an empty edit deletes it. */
    fun updateMemory(id: String, text: String) {
        val t = text.trim().take(MemKit.MAX_ENTRY_CHARS)
        val m = memories.firstOrNull { it.id == id } ?: return
        if (t.isEmpty()) { memories.remove(m) } else { m.text = t; m.updatedAt = System.currentTimeMillis() }
        saveMemory()
    }

    /** Wishlist item 3: the saved generation parameters for one model, or
     *  null when none were set (the request then sends nothing extra). */
    fun params(pid: String, model: String): ModelParams.Params? =
        synchronized(modelParams) { modelParams[ModelParams.key(pid, model)] }

    /** Wishlist item 3: save or clear a model's generation parameters; both
     *  null clears. */
    fun setParams(pid: String, model: String, temperature: Double?, maxTokens: Int?) {
        val k = ModelParams.key(pid, model)
        synchronized(modelParams) {
            if (temperature == null && maxTokens == null) modelParams.remove(k)
            else modelParams[k] = ModelParams.Params(
                ModelParams.Params.sanitize(temperature),
                maxTokens?.let { if (it > 0) minOf(it, ModelParams.MAX_TOKENS_CAP) else null })
        }
        saveMemory()   // config-only save; chats.json is untouched by this
    }

    /** Wishlist item 10: delete a memory from MemoryActivity. */
    fun deleteMemory(id: String) {
        memories.removeAll { it.id == id }
        saveMemory()
    }

    private fun scheduleSave(epoch: Int) {
        synchronized(lock) {
            // R1 (Muse, Dec 15): a schedule captured before a restore/wipe
            // quiesce began is stale — drop it. While quiesced, drop too:
            // the release path schedules the flush itself (restore) or
            // deliberately schedules nothing (wipe).
            if (epoch != saveEpoch || quiesced) return
            if (saveScheduled) return
            val delay = (SAVE_DEBOUNCE_MS - (System.currentTimeMillis() - lastSaveMs)).coerceAtLeast(0L)
            saveScheduled = true
            pendingFlush = saveExecutor.schedule({ flushNow() }, delay, TimeUnit.MILLISECONDS)
        }
    }

    /** P0-3: quiesce pending saves and hold the store lock across a backup
     *  restore or danger-zone wipe. A flush landing between the atomic file
     *  writes and the reload used to rewrite the OLD in-memory state over the
     *  restored files (restore silently undone), and a flush snapshotting
     *  mid-reload could write empty lists. Inside this block no flush runs:
     *  the pending one is cancelled, the dirty flags are cleared, and any
     *  save() called during the block marks flags for the flush that runs
     *  after release (which then writes the restored state). */
    internal fun <T> withRestoreQuiesced(resave: Boolean = true, block: () -> T): T {
        // 6c: the lock is now held only to flip the quiesce — the block runs
        // WITHOUT it, so a UI-thread save() no longer blocks for the whole
        // restore/wipe file IO. flushNow checks quiesced under the same lock
        // before consuming the dirty flags or writing, which is what makes
        // the restore race impossible: snapshot and write are one atomic
        // unit under the lock, and both are skipped while quiesced.
        synchronized(lock) {
            // R1: invalidate every save captured before this quiesce — its
            // scheduleSave() may still be in flight outside the lock.
            saveEpoch++
            try { pendingFlush?.cancel(false) } catch (e: Exception) {}
            pendingFlush = null
            saveScheduled = false
            quiesced = true
        }
        try {
            val r = block()
            synchronized(lock) {
                quiesced = false
                // Muse residual A7 (Dec 15): the unconditional clear here
                // could drop a save() that landed while the restore/wipe
                // block ran — its flag was wiped before any flush consumed
                // it. The flags are no longer cleared: the flush below
                // always writes the FULL current state, so a stale flag
                // costs one extra full write, never a lost save.
                if (resave) {
                    scheduleSave(saveEpoch)
                } else {
                    // R1: bump again so a save captured DURING the wipe
                    // block cannot schedule after release either.
                    saveEpoch++
                    // R1 (Muse regression, Dec 15): a WIPE releases the
                    // quiesce with the OLD in-memory state still loaded.
                    // Rescheduling a 0-delay flush here used to write the
                    // pre-wipe config/chats back to disk BEFORE the
                    // caller's reload read them — the wipe resurrected
                    // itself. A wipe therefore releases WITHOUT a resave:
                    // the pending flush stays cancelled, the flags clear,
                    // nothing is scheduled; the caller reloads the wiped
                    // disk and the next real save writes the fresh state.
                    try { pendingFlush?.cancel(false) } catch (e: Exception) {}
                    pendingFlush = null
                    saveScheduled = false
                    configDirty = false
                    chatsDirty = false
                }
            }
            return r
        } catch (e: Throwable) {
            synchronized(lock) {
                quiesced = false
                if (resave) {
                    // 6c: a pending save is never dropped, even when the block
                    // throws — re-mark both files and let the flush write the
                    // current in-memory state.
                    configDirty = true
                    chatsDirty = true
                    scheduleSave(saveEpoch)
                } else {
                    saveEpoch++
                    // R1: the same rule on the failure path — a wipe that
                    // throws must not flush the old in-memory state back
                    // over the deleted files either.
                    try { pendingFlush?.cancel(false) } catch (e: Exception) {}
                    pendingFlush = null
                    saveScheduled = false
                    configDirty = false
                    chatsDirty = false
                }
            }
            throw e
        }
    }

    // Item 10: why the whole-file writes stay. The dirty-flag + debounce +
    // atomic tmp-rename + rotating-backup design here is crash-safe by
    // construction: a reader never sees a partial file and a crash loses at
    // most the debounce window. Per-chat incremental writes would split one
    // file into many, need a migration, and open partial-state windows the
    // atomic rename now excludes — for a chats.json that stays small.
    // Revisit only if a single chat grows to megabytes on disk.
    // P2-1: per-file dirty flags. Default true so the very first save writes
    // both files; afterwards each file is rewritten only when something in it
    // actually changed.
    @Volatile private var configDirty = true
    @Volatile private var chatsDirty = true
    /** P0-3: the currently scheduled flush, cancellable for a restore/wipe. */
    @Volatile private var pendingFlush: java.util.concurrent.ScheduledFuture<*>? = null
    /** P0-3: true while a backup restore or danger-zone wipe is running.
     *  flushNow checks it under the lock and skips, so no flush can write
     *  between the restore/wipe file writes and the reload, or after a wipe. */
    @Volatile private var quiesced = false
    /** R1 (Muse, Dec 15): bumped when a restore/wipe quiesce starts and
     *  when a wipe releases. save() captures it with its dirty-set;
     *  scheduleSave() drops captures from an older epoch, so a split save
     *  can never flush pre-wipe state after the wipe. Guarded by lock. */
    private var saveEpoch = 0

    /** Keep a copy of the last good file, so a corrupt file can be recovered.
     *  v1.5.1: NEVER rotate a .bak that holds more data than the live file.
     *  The old unconditional rotation destroyed the only good copy after a
     *  lost/emptied live file: the recreated small file rotated the rich .bak
     *  away on the very next launch. Size is a heuristic — a legitimately
     *  shrunken store keeps a stale-but-larger .bak, which only ever surfaces
     *  when the live file is corrupt, missing or empty; a stale recovery beats
     *  an empty app, and the danger-zone wipe deletes the .bak files too, so
     *  a wiped device stays wiped. */
    internal fun backupFile(f: File) {
        try {
            val bak = File(f.parentFile, f.name + ".bak")
            // P0 v1.5.1: an empty or unparseable source must never replace a
            // .bak that may be the only good copy left.
            if (!f.exists() || f.length() == 0L || !fileParses(f)) return
            if (bak.exists() && bak.length() > f.length()) return
            f.copyTo(bak, overwrite = true)
        } catch (e: Exception) {}
    }

    /** P0 v1.5.1: does this store file parse at its top level? Used by the
     *  backup rotation guard. */
    private fun fileParses(f: File): Boolean = try {
        if (f.name == "chats.json") JSONArray(f.readText()) else JSONObject(f.readText())
        true
    } catch (e: Exception) { false }

    /** v1.5.1 data-loss recovery. Which text a load() should parse for one
     *  store file: the live file when it is well-formed and holds data,
     *  otherwise the .bak when the .bak is well-formed AND holds data.
     *  recovered=true means the returned text came from the .bak;
     *  liveCorrupt=true means the live file exists but does not parse
     *  (load() keeps it as .bad for diagnosis). */
    internal class Pick(val text: String?, val recovered: Boolean, val liveCorrupt: Boolean)

    internal fun loadText(f: File, siblingEmpty: Boolean): Pick {
        val bak = File(f.parentFile, f.name + ".bak")
        val live = try { if (f.exists()) f.readText() else null } catch (e: Exception) { null }
        val bakRaw = try { if (bak.exists()) bak.readText() else null } catch (e: Exception) { null }
        fun ok(t: String): Boolean = try {
            if (f.name == "chats.json") JSONArray(t) else JSONObject(t); true
        } catch (e: Exception) { false }
        fun holdsData(t: String): Boolean = try {
            if (f.name == "chats.json") JSONArray(t).length() > 0
            else configHoldsData(JSONObject(t))  // P0-4: settings data counts too
        } catch (e: Exception) { false }
        if (live != null && ok(live)) {
            // The both-files-lost signature: live parses but holds no data,
            // the sibling file is empty/missing too, and a richer well-formed
            // .bak sits beside it — trust the .bak. One file legitimately
            // emptied (the user deleted all providers but kept their chats)
            // does NOT trigger: the sibling check refuses.
            if (!holdsData(live) && siblingEmpty && bakRaw != null && ok(bakRaw) &&
                holdsData(bakRaw) && bak.length() > f.length())
                return Pick(bakRaw, true, false)
            return Pick(live, false, false)
        }
        // Live missing or unparseable: recover from a well-formed .bak; with
        // no usable .bak, return null so the load-failed flag keeps the save
        // side from ever overwriting the (possibly recoverable) live file.
        if (bakRaw != null && ok(bakRaw) && holdsData(bakRaw))
            return Pick(bakRaw, true, live != null)
        // P0-3: a live file EXISTS here (corrupt) but no usable .bak was
        // found. liveCorrupt=true makes load() set the load-failed flag and
        // keep the bytes as .bad — the end-of-load save used to flush the
        // empty in-memory state straight over this recoverable file.
        // live == null (fresh install) stays false, so a fresh install
        // still saves normally.
        return Pick(null, false, live != null)
    }

    /** P0-4, testable: does a config.json OBJECT hold user data? The file
     *  arrays (providers/folders/memories) PLUS the Settings-held data:
     *  MCP servers, combos and the LAN server's client keys. A config
     *  holding ONLY settings data used to read as empty, so a richer .bak
     *  won the both-lost signature and resurrected deleted providers while
     *  the MCP config and its auth headers vanished. */
    internal fun configHoldsData(jo: JSONObject): Boolean =
        (jo.optJSONArray("providers")?.length() ?: 0) > 0 ||
            (jo.optJSONArray("folders")?.length() ?: 0) > 0 ||
            (jo.optJSONArray("memories")?.length() ?: 0) > 0 ||
            // Recheck P2-1 (Dec 16): the top-level usage sections are user
            // data too — a config holding only stats/events/modelParams
            // read as empty, so a richer .bak won the both-lost signature
            // and the end-of-load save overwrote them. The persisted "log"
            // is deliberately NOT counted: every saved config carries log
            // lines, so counting it would make every live file "hold
            // data" and the both-lost .bak recovery could never fire.
            (jo.optJSONObject("stats")?.length() ?: 0) > 0 ||
            (jo.optJSONArray("events")?.length() ?: 0) > 0 ||
            (jo.optJSONObject("modelParams")?.length() ?: 0) > 0 ||
            settingsHoldsData(jo.optJSONObject("settings") ?: JSONObject())

    internal fun settingsHoldsData(sj: JSONObject): Boolean {
        if ((sj.optJSONArray("mcpServers")?.length() ?: 0) > 0 ||
            (sj.optJSONArray("combos")?.length() ?: 0) > 0 ||
            (sj.optJSONArray("clientKeys")?.length() ?: 0) > 0) return true
        // Recheck P2-1 (Dec 16): settings secrets and scalars count too.
        // A live config holding only a unified/search key or a custom
        // system prompt used to read as empty: the both-lost recovery
        // resurrected a richer .bak over it (live-only secrets lost on
        // the end-of-load save), and a .bak holding only such data was
        // refused as a recovery source. Only NON-DEFAULT values count —
        // a fresh install's serialised defaults must still read empty
        // or the both-lost signature can never fire.
        for (f in settingsSecretFields)
            if (sj.optString(f).isNotBlank()) return true
        val prompt = sj.optString("systemPrompt")
        if (prompt.isNotBlank() && prompt != "You are a helpful assistant.") return true
        for (f in listOf("defaultProviderId", "defaultModel", "lastUsedModel",
                "activeComboId", "comboTestSummary", "searchDateFilter"))
            if (sj.optString(f).isNotBlank()) return true
        if (sj.optString("theme", "dark") != "dark" ||
            sj.optString("themeStyle", "classic") != "classic" ||
            sj.optString("searchProvider", "auto") != "auto" ||
            sj.optString("imageQuality", "balanced") != "balanced" ||
            sj.optInt("serverPort", 3001) != 3001 ||
            sj.optDouble("estPricePerM", 0.0) != 0.0 ||
            sj.optBoolean("onboarded", false) ||
            sj.optBoolean("searchOn", false) ||
            sj.optBoolean("toolsOn", false) ||
            sj.optBoolean("searchDeep", false) ||
            sj.optBoolean("deepThinkOn", false) ||
            sj.optBoolean("dynamicColor", false) ||
            sj.optBoolean("serverTls", false) ||
            sj.optBoolean("serverAutoStart", false) ||
            sj.optBoolean("searchParallelRace", false) ||
            !sj.optBoolean("autoFailover", true) ||
            !sj.optBoolean("serverBatteryGuard", true) ||
            !sj.optBoolean("searchBraveOn", true) ||
            !sj.optBoolean("searchTavilyOn", true) ||
            !sj.optBoolean("searchSerperOn", true) ||
            !sj.optBoolean("searchExaOn", true)) return true
        // Prompt templates: the five shipped defaults serialise into
        // every config, so only a list that DIFFERS from them is data.
        val tpl = sj.optJSONArray("promptTemplates")
        if (tpl != null) {
            val defaults = listOf(
                "Summarize this in simple words:\n\n",
                "Translate to Bangla:\n\n",
                "Explain step by step:\n\n",
                "Find the bug in this code and fix it:\n\n",
                "Proofread and improve this text:\n\n")
            val cur = (0 until tpl.length()).map { tpl.optString(it) }
            if (cur != defaults) return true
        }
        val dm = sj.optJSONObject("deadModels")
        if (dm != null) {
            val kit = dm.keys()
            while (kit.hasNext())
                if ((dm.optJSONArray(kit.next())?.length() ?: 0) > 0) return true
        }
        if ((sj.optJSONObject("comboResults")?.length() ?: 0) > 0 ||
            (sj.optJSONObject("comboResultDetails")?.length() ?: 0) > 0) return true
        return false
    }

    /** v1.5.1: does this store file hold (or parse to) any user data? A
     *  missing or empty file counts as empty — it is the sibling check that
     *  keeps the empty-state .bak recovery from firing when only one file
     *  was legitimately emptied. P0-4: an UNPARSEABLE file is NOT empty —
     *  it may be corrupt-but-recoverable, and counting it empty let the
     *  .bak recovery fire over it. */
    internal fun fileLooksEmpty(f: File): Boolean = try {
        if (!f.exists()) true
        else if (f.name == "chats.json") JSONArray(f.readText()).length() == 0
        else !configHoldsData(JSONObject(f.readText()))
    } catch (e: Exception) { false }

    /** v1.5.1: the config.json entry parser, extracted verbatim from load()
     *  so the JVM suite can drive the real load path (serialize in the exact
     *  save format, parse back) without the Android Context wiring. */
    internal fun applyConfigJson(j: JSONObject): Int {
        var skipped = 0
        try { settings = Settings.from(j.optJSONObject("settings") ?: JSONObject()) } catch (e: Exception) {}
        seeded = j.optBoolean("seeded", false)
        val pa = j.optJSONArray("providers")
        // P0-2: one bad provider entry must not kill all providers.
        if (pa != null) for (i in 0 until pa.length()) {
            try { synchronized(providers) { providers.add(Provider.from(pa.getJSONObject(i))) } }
            catch (e: Exception) { skipped++; Store.log("skip corrupt provider entry " + i) }
        }
        // v0.6.0: folders (one bad entry must not kill the list).
        // v0.9.0: routing stats.
        val sa = j.optJSONObject("stats")
        if (sa != null) {
            val keys = sa.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                try { stats[k] = Stats.from(sa.getJSONObject(k)) } catch (e: Exception) { skipped++ }
            }
        }
        // v1.3.12 §10.5: the analytics event log (one bad entry skipped).
        val ea = j.optJSONArray("events")
        if (ea != null) for (i in 0 until ea.length()) {
            try { events.add(UsageEvent.from(ea.getJSONObject(i))) } catch (e: Exception) { skipped++; Store.log("skip corrupt analytics event " + i) }
        }
        // P1-6: a backup can carry far more events than the cap — trim in one
        // pass after the parse instead of letting the list grow unbounded.
        if (events.size > EVENT_CAP) events.subList(0, events.size - EVENT_CAP).clear()
        val fa = j.optJSONArray("folders")
        if (fa != null) for (i in 0 until fa.length()) {
            try { folders.add(Folder.from(fa.getJSONObject(i))) }
            catch (e: Exception) { skipped++; Store.log("skip corrupt folder entry " + i) }
        }
        // Wishlist item 3: per-model params (one bad entry must not kill the map).
        val mpa = j.optJSONObject("modelParams")
        if (mpa != null) {
            val it2 = mpa.keys()
            while (it2.hasNext()) {
                val k = it2.next()
                try { modelParams[k] = ModelParams.Params.from(mpa.getJSONObject(k)) }
                catch (e: Exception) { skipped++; Store.log("skip corrupt modelParams entry " + k) }
            }
        }
        // Wishlist item 10: persistent memory (one bad entry must not kill the list).
        val ma = j.optJSONArray("memories")
        if (ma != null) for (i in 0 until ma.length()) {
            try { memories.add(MemKit.Entry.from(ma.getJSONObject(i))) }
            catch (e: Exception) { skipped++; Store.log("skip corrupt memory entry " + i) }
        }
        return skipped
    }

    /** Same extraction for the chats.json entry parser. */
    internal fun applyChatsJson(a: JSONArray): Int {
        var skipped = 0
        // P0-2: one bad chat entry must not kill all chats.
        for (i in 0 until a.length()) {
            try {
                    val conv = Conversation.from(a.getJSONObject(i))
                    // R2-C P1-8: a tail left partial by process death
                    // mid-stream reloads as fragment + error/Retry,
                    // never as a completed reply. Conversion only
                    // appends/relabels — it deletes nothing, and a
                    // load-failed file never reaches here.
                    markInterruptedTail(conv.messages, System.currentTimeMillis())
                    chats.add(conv)
                }
            catch (e: Exception) { skipped++; Store.log("skip corrupt chat entry " + i) }
        }
        return skipped
    }


    /** Atomic tmp-file + rename write of both files. Call from onPause. */
    /** v1.0.0: drop the in-memory state and re-read the store files — used by
     *  backup restore and the danger-zone wipe. */
    fun reload(ctx: Context) {
        clearStateForReload()
        load(ctx)
    }

    /** Recheck P2 (Muse, Dec 16): every in-memory collection reload()
     *  drops before load() re-reads the files, extracted so the JVM suite
     *  can pin the wipe/restore reset without a Context. logLines is the
     *  point: it was NOT cleared, so load()'s merge kept the pre-wipe
     *  lines as "during" and the next save re-persisted them into
     *  config.json after Delete everything (and duplicated the log after
     *  a backup restore). Lines logged DURING the following load() still
     *  survive through mergePersistedLog below. */
    internal fun clearStateForReload() {
        loaded = false
        chats.clear()
        providers.clear()
        folders.clear()
        memories.clear()
        modelParams.clear()
        stats.clear()
        // P2-5: a reload used to keep the old events list (restore duplicated
        // every event) and the old load-failure flags (one corrupt file
        // blocked saves forever, even after a good restore).
        events.clear()
        synchronized(logLines) { logLines.clear() }
        configLoadFailed = false
        chatsLoadFailed = false
        configReentryUnlocked = false
        clearLockedBaseline()  // Recheck P2-2
        seeded = false
    }

    /** Recheck P2 (Muse, Dec 16): load()'s persisted-log merge, extracted
     *  unchanged so the suite can drive reset -> merge -> save. [la] is the
     *  log array read back from config.json; lines logged during this load
     *  (load-skip diagnostics) are kept after the persisted history. After
     *  clearStateForReload() the only "during" lines are those, never the
     *  pre-wipe/pre-restore log. */
    internal fun mergePersistedLog(la: JSONArray) {
        synchronized(logLines) {
            // Follow-up: diagnostics logged BEFORE the persisted log takes
            // over (the load-skip lines) used to be wiped by this clear —
            // they are kept, appended after the persisted history.
            val during = ArrayList(logLines)
            logLines.clear()
            for (i in 0 until la.length()) logLines.add(la.optString(i))
            logLines.addAll(during)
            while (logLines.size > LOG_CAP) logLines.removeAt(0)
        }
    }

    fun saveNow() {
        // P1-2: the flags are set UNDER the store lock, the same monitor a
        // running flush holds across its snapshot + consuming clear + write.
        // Set outside the lock, a flush could clear them between this set and
        // this flushNow's snapshot and write nothing — the onPause edit sat
        // unsaved until some later save.
        synchronized(lock) { configDirty = true; chatsDirty = true }
        flushNow()
    }

    /** P2-A: async twin of saveNow() — dirty flags under the lock, then the
     *  flush runs on the save executor instead of the caller's thread. onPause
     *  used to serialise the whole store and fsync two files ON THE UI THREAD
     *  (a visible ANR window on a big store). Callers that must read the files
     *  right after the flush (the backup export) keep the synchronous
     *  saveNow(). */
    fun saveNowAsync() {
        synchronized(lock) {
            configDirty = true
            chatsDirty = true
            // R1: never schedule a 0-delay flush into a quiesce — it would
            // run the moment the wipe releases, over the wiped disk. The
            // dirty flags stay set; restore release flushes them, wipe
            // release clears them.
            if (quiesced || saveScheduled) return
            saveScheduled = true
            pendingFlush = saveExecutor.schedule({ flushNow() }, 0, TimeUnit.MILLISECONDS)
        }
    }

    /** Internal: writes only the files whose P2-1 dirty flag is set. */
    /** P0-2: the save snapshot must mirror EVERY field Msg/Conversation
     *  persist through toJson()/from(): role, content, ts, tokens, srcs, atts,
     *  queued, partial, thinking, toolCalls, deepArm; id, title, providerId,
     *  modelId, createdAt, updatedAt, folderId, pinned, compSummary,
     *  compThrough, compRetryAt, lastServedModel, lastServedKey, messages. The v1.4.6
     *  hand-copy dropped thinking,
     *  partial, compRetryAt and lastServedModel — every save wiped Show-
     *  Thinking text, the duplicate-reply guard, compaction backoff and the
     *  last-reply picker marker until some later save. Memory-only fields
     *  (thinkOpen, thinkSecs) stay out. Extracted so the JVM suite can
     *  round-trip snapshot -> toJson -> from and pin the mirror. */
    internal fun snapshotConversation(c: Conversation): Conversation {
        val cc = Conversation(c.id, c.title, c.providerId, c.modelId,
            c.createdAt, c.updatedAt,
            c.messages.map { m ->
                val mm = Msg(m.role, m.content, m.ts, m.tokens, ArrayList(m.atts))
                mm.srcs.addAll(m.srcs)
                mm.queued = m.queued
                mm.partial = m.partial
                mm.thinking = m.thinking
                mm.toolCalls = m.toolCalls
                // E (Muse, Dec 15): the queued Deep Research arm must ride
                // the snapshot — every save serialises THIS copy, so
                // without the field the arm died with the process and the
                // queued message flushed without its deep pass.
                mm.deepArm = m.deepArm
                mm
            }.toMutableList(),
            c.folderId, c.pinned)
        cc.compSummary = c.compSummary
        cc.compThrough = c.compThrough
        cc.compRetryAt = c.compRetryAt
        cc.lastServedModel = c.lastServedModel
        // E r6 (Muse residue, recheck P2): the snapshot dropped
        // lastServedKey — every save wiped the last-reply picker's exact
        // key marker even though toJson()/from() carry it.
        cc.lastServedKey = c.lastServedKey
        return cc
    }

    private fun flushNow() {
        val ctx: Context
        var cfgText: String? = null
        var chatsText: String? = null
        // P0-3: snapshot everything under the lock first. UI-thread mutations
        // never take this lock, so serialising the live lists could throw
        // ConcurrentModificationException on the save thread. The snapshot
        // (lists + messages + attachments) is fully detached from live data.
        // v0.5.1: the snapshot/serialise is wrapped so a failure here can
        // never kill the app — an uncaught exception on the save thread
        // reaches the default handler and the process is killed, which
        // looks exactly like a launch crash ~2 s after opening the app.
        synchronized(lock) {
            saveScheduled = false
            lastSaveMs = System.currentTimeMillis()
            // Follow-up (Muse item 1): a flush that arrived before the
            // context exists used to strand its dirty flags — schedule the
            // backoff retry so the flush re-runs once the context arrives.
            if (appCtx == null) {
                if (configDirty || chatsDirty) scheduleRetryLocked()
                return
            }
            ctx = appCtx!!
            // P0-3: while a restore/wipe is quiesced this flush does nothing
            // and leaves the dirty flags set — the flush that runs after the
            // quiesce releases writes the then-current state.
            if (quiesced) return
            try {
                // P2-6 (recheck part 3): copy under synchronized(providers)
                // — the store lock alone does not stop UI/import threads
                // mutating the list mid-copy (CME / torn snapshot).
                val provSnap = synchronized(providers) { ArrayList(providers) }
                val folderSnap = ArrayList(folders)
                val memSnap = ArrayList(memories)
                // v1.3.1: a stream thread can add/remove a row mid-iteration
                // and kill the whole save with ConcurrentModificationException
                // (seen on device). The mutation is momentary, so retry the
                // snapshot a few times instead of losing the save cycle.
                var chatSnap: List<Conversation>? = null
                for (snapTry in 0 until 3) {
                    try {
                        chatSnap = chats.map { c ->
                            // P0-2: the snapshot must carry EVERY persisted
                            // field — snapshotConversation() holds the mirror
                            // list and the JVM suite round-trips it.
                            snapshotConversation(c)
                        }
                        break
                    } catch (e: ConcurrentModificationException) {
                        try { Thread.sleep(25) } catch (ie: Exception) {}
                    }
                }
                val snap = chatSnap ?: throw IllegalStateException("chat snapshot retry exhausted")
                // P0-1: the serialisation IS the abort point. Any key that
                // cannot encrypt (a keystore hiccup mid-flush) makes the
                // builder return null, and the flush below keeps the dirty
                // flags instead of publishing "" over the ciphertext on
                // disk. A failed load returns null the same way.
                cfgText = buildConfigJson(provSnap, folderSnap, memSnap, snap)
                chatsText = buildChatsJson(snap)
            } catch (e: Exception) {
                TraceLog.log("save", "saveNow FAILED: " + e.javaClass.simpleName +
                    ": " + (e.message ?: ""))
                // P1-1: a failed snapshot/serialise used to strand the save —
                // the dirty flags stayed set but nothing was scheduled, so the
                // mutation never reached disk until some later save() call.
                // Keep the flags and reschedule a retry with backoff.
                configDirty = true
                chatsDirty = true
                scheduleRetryLocked()
                return
            }
            // P0-3: the flags are consumed and the files written UNDER the
            // same lock the snapshot was taken under (and that restore/wipe
            // quiesce holds), so a flush can never interleave with a restore
            // or a wipe: the quiesced check, the snapshot and the write all
            // happen inside one lock hold, and a restore can't swap the files
            // underneath a flush that already snapped. P2-1: consumption
            // stays after a successful snapshot, so a failed serialise still
            // schedules a full rewrite next time. P1-3: save()/saveChats()/
            // saveMemory() set these same flags under this lock, so a save
            // that lands after this snapshot can only set its flag after the
            // consuming clear below — it schedules its own flush and nothing
            // is lost.
            val writeConfig = cfgText != null && configDirty
            val writeChats = chatsText != null && chatsDirty
            // P0-1: an aborted serialise (encrypt failure, failed load)
            // keeps its dirty flag — the next flush retries the write, so a
            // keystore hiccup delays a save instead of wiping every key.
            // Clearing the flag unconditionally would drop the keys' next
            // save for good.
            // P1-1: each dirty flag clears only after ITS file write actually
            // succeeded. Cleared before the write, a disk-full or IO failure
            // dropped the mutation for good; now the failed file keeps its
            // flag and the flush reschedules itself with backoff, so the
            // mutation persists once the fault clears.
            var cfgFailed = false
            var chatsFailed = false
            if (writeConfig) {
                try { atomicWrite(File(ctx.filesDir, "config.json"), cfgText!!) }
                catch (e: Exception) {
                    TraceLog.log("save", "config write FAILED: " + e.javaClass.simpleName +
                        ": " + (e.message ?: ""))
                    cfgFailed = true
                }
            }
            if (writeChats) {
                try { atomicWrite(File(ctx.filesDir, "chats.json"), chatsText!!) }
                catch (e: Exception) {
                    TraceLog.log("save", "chats write FAILED: " + e.javaClass.simpleName +
                        ": " + (e.message ?: ""))
                    chatsFailed = true
                }
            }
            if (cfgText != null && !cfgFailed) configDirty = false
            if (chatsText != null && !chatsFailed) chatsDirty = false
            // Follow-up (Muse item 1): a null serialise (an encrypt failure
            // inside the builder) kept its dirty flag but scheduled nothing —
            // the mutation waited for some unrelated later save. Reschedule
            // with backoff, EXCEPT the config load-failed state, which blocks
            // every config write by design and must not spin.
            // Muse residual A1 (Dec 15): two more holes closed here.
            // (a) A chats.json that failed to LOAD makes buildChatsJson
            // return null forever — that was treated like an encrypt hiccup
            // and spun at the 2 s backoff floor forever; it is now guarded
            // exactly like the config side. (b) The reset below ran on any
            // outcome that was not a write failure — including the
            // null-serialise retries — so a persistently failing serialise
            // never left the 2 s floor. The reset now runs only when this
            // flush owes no retry at all (decision in flushRetryWanted).
            val retryWanted = flushRetryWanted(cfgText, chatsText, cfgFailed, chatsFailed,
                configDirty, chatsDirty, configLoadFailed, chatsLoadFailed)
            if (cfgText == null && configDirty && !configLoadFailed) scheduleRetryLocked()
            if (chatsText == null && chatsDirty && !chatsLoadFailed) scheduleRetryLocked()
            TraceLog.log("save", "saveNow done cfg=" + writeConfig + " chats=" + writeChats)
            if (retryWanted) scheduleRetryLocked()
            else retryBackoffMs = 0L
        }
    }

    /** P1-1: a failed flush retries itself with exponential backoff
     *  (2 s doubling to a 60 s cap) instead of stranding the mutation until
     *  some unrelated later save happens to run. */
    private var retryBackoffMs = 0L
    private const val RETRY_BACKOFF_MS = 2000L
    private const val RETRY_BACKOFF_MAX_MS = 60_000L
    private fun scheduleRetryLocked() {
        if (saveScheduled) return
        retryBackoffMs = if (retryBackoffMs <= 0L) RETRY_BACKOFF_MS
            else (retryBackoffMs * 2).coerceAtMost(RETRY_BACKOFF_MAX_MS)
        saveScheduled = true
        pendingFlush = saveExecutor.schedule({ flushNow() }, retryBackoffMs, TimeUnit.MILLISECONDS)
        TraceLog.log("save", "flush retry scheduled in " + retryBackoffMs + " ms (P1-1)")
    }

    /** Muse residual A1 (Dec 15), testable core: does this flush outcome owe
     *  a backoff retry? A null serialise counts ONLY while its load-failed
     *  guard is clear (a failed load blocks its writes by design and must
     *  never spin); a completed pair with both writes OK owes nothing. */
    internal fun flushRetryWanted(cfgText: String?, chatsText: String?, cfgFailed: Boolean,
        chatsFailed: Boolean, cfgDirty: Boolean, chatsDirty: Boolean,
        cfgLoadFailed: Boolean, chatsLoadFailed: Boolean): Boolean =
        (cfgText == null && cfgDirty && !cfgLoadFailed) ||
        (chatsText == null && chatsDirty && !chatsLoadFailed) ||
        cfgFailed || chatsFailed

    /** P1-6: a backup that omits settings/folders/memories must not erase the
     *  live ones — the missing sections are filled from the current state,
     *  already in its on-disk form, before the restore's wholesale config
     *  write. Backup.restore calls this right before the write. */
    internal fun fillMissingSections(cfg: JSONObject): List<String> {
        val broken = ArrayList<String>()
        synchronized(lock) {
            if (!cfg.has("settings")) {
                // Recheck P2-3 (Dec 16): settings.toJson() encrypts the
                // live secrets — with the vault encrypt path failing
                // mid-session those serialised as "" into the restored
                // config and the post-restore reload lost them, with no
                // warning (Backup.rekey reports its failures; this did
                // not). A field that failed to encrypt now keeps the
                // ciphertext already on disk verbatim; only a secret
                // with no disk ciphertext to keep joins the broken list
                // the restore summary names.
                KeyVault.resetEncFailTally()
                val sj = settings.toJson()
                if (KeyVault.encFailTally() > 0) {
                    val disk = readDiskConfigForMerge()
                        ?.optJSONObject("settings")
                    for (f in settingsSecretFields) {
                        if (settingsSecretValue(f).isBlank() ||
                            sj.optString(f).isNotBlank()) continue
                        val ct = disk?.optString(f) ?: ""
                        if (ct.isNotBlank()) sj.put(f, ct)
                        else if (!broken.contains("settings · " + f))
                            broken.add("settings · " + f)
                    }
                    val outCk = sj.optJSONArray("clientKeys")
                    if (outCk != null) for (i in 0 until outCk.length()) {
                        val o = outCk.optJSONObject(i) ?: continue
                        val live = settings.clientKeys
                            .firstOrNull { it.id == o.optString("id") } ?: continue
                        if (live.key.isBlank() ||
                            o.optString("key").isNotBlank()) continue
                        var ct = ""
                        val dca = disk?.optJSONArray("clientKeys")
                        if (dca != null) for (j in 0 until dca.length()) {
                            val d = dca.optJSONObject(j) ?: continue
                            if (d.optString("id") == live.id) ct = d.optString("key")
                        }
                        if (ct.isNotBlank()) o.put("key", ct)
                        else {
                            val owner = "client key " +
                                live.name.ifBlank { live.id }
                            if (!broken.contains(owner)) broken.add(owner)
                        }
                    }
                    val outMcp = sj.optJSONArray("mcpServers")
                    if (outMcp != null) for (i in 0 until outMcp.length()) {
                        val o = outMcp.optJSONObject(i) ?: continue
                        val live = settings.mcpServers
                            .firstOrNull { it.id == o.optString("id") } ?: continue
                        if (live.headerValue.isBlank() ||
                            o.optString("headerValue").isNotBlank()) continue
                        var ct = ""
                        val dma = disk?.optJSONArray("mcpServers")
                        if (dma != null) for (j in 0 until dma.length()) {
                            val d = dma.optJSONObject(j) ?: continue
                            if (d.optString("id") == live.id)
                                ct = d.optString("headerValue")
                        }
                        if (ct.isNotBlank()) o.put("headerValue", ct)
                        else {
                            val owner = "MCP server " +
                                live.name.ifBlank { live.id }
                            if (!broken.contains(owner)) broken.add(owner)
                        }
                    }
                }
                cfg.put("settings", sj)
            }
            if (!cfg.has("folders")) cfg.put("folders", JSONArray(folders.map { it.toJson() }))
            if (!cfg.has("memories")) cfg.put("memories", JSONArray(memories.map { it.toJson() }))
        }
        return broken
    }

    /** P2-A: after a backup restore, drop attachment refs whose files are
     *  not on this device (a backup carries no attachment bytes — every
     *  restored ref used to render broken / fail on open). A same-device
     *  restore keeps its own attachment files and loses nothing. */
    internal fun pruneMissingAttachments(): Int =
        try { Backup.pruneMissingAtts(chats.toList(), Attachments.homeDir()) }
        catch (e: Exception) { 0 }

    /** A10: the settings fields encrypted at rest (Models.Settings.toJson).
     *  The vault-locked merge save treats exactly these as secrets. */
    private val settingsSecretFields = listOf("unifiedKey", "searchBraveKey",
        "searchTavilyKey", "searchSerperKey", "searchExaKey")

    private fun settingsSecretValue(field: String): String = when (field) {
        "unifiedKey" -> settings.unifiedKey
        "searchBraveKey" -> settings.searchBraveKey
        "searchTavilyKey" -> settings.searchTavilyKey
        "searchSerperKey" -> settings.searchSerperKey
        "searchExaKey" -> settings.searchExaKey
        else -> ""
    }

    /** A10: the on-disk config, parsed, for the vault-locked merge save.
     *  Null (missing/unreadable/corrupt) keeps the P0-2 refusal — a
     *  corrupt file is never overwritten, re-entered keys or not. */
    private fun readDiskConfigForMerge(): JSONObject? {
        val cf = try { configLocator() } catch (e: Exception) { null } ?: return null
        if (!cf.exists() || cf.length() == 0L) return null
        return try { JSONObject(cf.readText()) } catch (e: Exception) { null }
    }

    private fun diskProvidersById(disk: JSONObject): Map<String, JSONObject> {
        val out = HashMap<String, JSONObject>()
        val pa = disk.optJSONArray("providers")
        if (pa != null) for (i in 0 until pa.length()) {
            val o = pa.optJSONObject(i) ?: continue
            if (!out.containsKey(o.optString("id"))) out[o.optString("id")] = o
        }
        return out
    }

    /** A10: key plaintexts the disk config can still prove for a provider
     *  (decryptable ciphertext, or legacy plaintext). A non-blank in-memory
     *  key outside this set can only have been typed in after the failed
     *  load — that is the re-entry that unlocks the merge save. */
    private fun diskProviderPlainKeys(diskProv: JSONObject): Set<String> {
        val out = HashSet<String>()
        val ka = diskProv.optJSONArray("keys")
        if (ka != null) for (i in 0 until ka.length()) {
            val p = KeyVault.decryptQuiet(ka.optString(i))
            if (!p.isNullOrBlank()) out.add(p)
        }
        val legacy = KeyVault.decryptQuiet(diskProv.optString("apiKey"))
        if (!legacy.isNullOrBlank()) out.add(legacy)
        return out
    }

    /** A10: did the user re-enter (or newly add) any secret while the
     *  config load was vault-locked? Compares every in-memory secret
     *  against what the disk file can prove; an unchanged secret that
     *  loaded fine (legacy plaintext / partial decrypt) does not unlock,
     *  so the end-of-load save still refuses and the file stays untouched
     *  until the user actually types a key. A disk config already marked
     *  vaultLockedMerge (a previous session's merge save) stays unlocked,
     *  so edits after a restart keep saving. */
    private fun hasReenteredSecret(provSnap: List<Provider>, disk: JSONObject): Boolean {
        if (disk.optBoolean("vaultLockedMerge", false)) return true
        val diskProvs = diskProvidersById(disk)
        for (p in provSnap) {
            val dp = diskProvs[p.id]
            val diskPlain = if (dp == null) emptySet() else diskProviderPlainKeys(dp)
            if (p.validKeys().any { it !in diskPlain }) return true
            val diskHeaders = dp?.optJSONObject("customHeaders")
            for ((name, value) in p.customHeaders) {
                if (value.isBlank()) continue
                val diskPlainH = diskHeaders?.optString(name)?.let {
                    KeyVault.decryptQuiet(it) }
                if (value != diskPlainH) return true
            }
        }
        val diskSettings = disk.optJSONObject("settings") ?: JSONObject()
        for (f in settingsSecretFields) {
            val v = settingsSecretValue(f)
            if (v.isNotBlank() && v != KeyVault.decryptQuiet(diskSettings.optString(f)))
                return true
        }
        val diskClientKeys = HashMap<String, JSONObject>()
        val dca = diskSettings.optJSONArray("clientKeys")
        if (dca != null) for (i in 0 until dca.length()) {
            val o = dca.optJSONObject(i) ?: continue
            if (!diskClientKeys.containsKey(o.optString("id")))
                diskClientKeys[o.optString("id")] = o
        }
        for (k in settings.clientKeys) {
            if (k.key.isBlank()) continue
            val diskPlain = diskClientKeys[k.id]?.let {
                KeyVault.decryptQuiet(it.optString("key")) }
            if (k.key != diskPlain) return true
        }
        val diskMcp = HashMap<String, JSONObject>()
        val dma = diskSettings.optJSONArray("mcpServers")
        if (dma != null) for (i in 0 until dma.length()) {
            val o = dma.optJSONObject(i) ?: continue
            if (!diskMcp.containsKey(o.optString("id"))) diskMcp[o.optString("id")] = o
        }
        for (m in settings.mcpServers) {
            if (m.headerValue.isBlank()) continue
            val diskPlain = diskMcp[m.id]?.let {
                KeyVault.decryptQuiet(it.optString("headerValue")) }
            if (m.headerValue != diskPlain) return true
        }
        return false
    }

    /** A10: explicit handling of the still-undecryptable old entries in a
     *  vault-locked merge save — every disk ciphertext that does not
     *  decrypt right now is copied VERBATIM into the outgoing config
     *  (provider key list, custom headers, settings secrets, client
     *  keys), unless the user replaced that exact slot with a re-entered
     *  value. Nothing is silently dropped: if the original keystore key
     *  ever heals, the old entries decrypt and come back alongside the
     *  re-entered ones; if it never heals, they ride along untouched.
     *  Returns how many entries were preserved. */
    private fun preserveUndecryptableSecrets(cj: JSONObject, disk: JSONObject): Int {
        var kept = 0
        val diskProvs = diskProvidersById(disk)
        val outProvs = cj.optJSONArray("providers")
        if (outProvs != null) for (i in 0 until outProvs.length()) {
            val o = outProvs.optJSONObject(i) ?: continue
            val dp = diskProvs[o.optString("id")] ?: continue
            val outKeys = o.optJSONArray("keys")
                ?: JSONArray().also { o.put("keys", it) }
            val existing = HashSet<String>()
            for (j in 0 until outKeys.length()) existing.add(outKeys.optString(j))
            val diskCts = ArrayList<String>()
            val dka = dp.optJSONArray("keys")
            if (dka != null) for (j in 0 until dka.length()) diskCts.add(dka.optString(j))
            diskCts.add(dp.optString("apiKey"))
            for (ct in diskCts.distinct()) {
                if (KeyVault.isEncrypted(ct) && KeyVault.decryptQuiet(ct) == null &&
                    ct !in existing) {
                    outKeys.put(ct); existing.add(ct); kept++
                }
            }
            val diskHeaders = dp.optJSONObject("customHeaders")
            if (diskHeaders != null) {
                val outHeaders = o.optJSONObject("customHeaders")
                    ?: JSONObject().also { o.put("customHeaders", it) }
                val names = diskHeaders.keys()
                while (names.hasNext()) {
                    val name = names.next()
                    val ct = diskHeaders.optString(name)
                    // Recheck P2-2: present-but-blank outgoing = the
                    // undecryptable header row still there (preserve);
                    // ABSENT outgoing = the user deleted the header row
                    // while vault-locked — do not copy it back.
                    if (KeyVault.isEncrypted(ct) && KeyVault.decryptQuiet(ct) == null &&
                        outHeaders.has(name) && outHeaders.optString(name).isBlank()) {
                        outHeaders.put(name, ct); kept++
                    }
                }
            }
        }
        val outSettings = cj.optJSONObject("settings")
        val diskSettings = disk.optJSONObject("settings")
        if (outSettings != null && diskSettings != null) {
            for (f in settingsSecretFields) {
                val ct = diskSettings.optString(f)
                if (KeyVault.isEncrypted(ct) && KeyVault.decryptQuiet(ct) == null &&
                    outSettings.optString(f).isBlank()) {
                    outSettings.put(f, ct); kept++
                }
            }
            val outClientKeys = outSettings.optJSONArray("clientKeys")
            if (outClientKeys != null) {
                val diskClientKeys = HashMap<String, JSONObject>()
                val dca = diskSettings.optJSONArray("clientKeys")
                if (dca != null) for (j in 0 until dca.length()) {
                    val o = dca.optJSONObject(j) ?: continue
                    if (!diskClientKeys.containsKey(o.optString("id")))
                        diskClientKeys[o.optString("id")] = o
                }
                for (j in 0 until outClientKeys.length()) {
                    val o = outClientKeys.optJSONObject(j) ?: continue
                    val ct = diskClientKeys[o.optString("id")]?.optString("key") ?: continue
                    if (KeyVault.isEncrypted(ct) && KeyVault.decryptQuiet(ct) == null &&
                        o.optString("key").isBlank()) {
                        o.put("key", ct); kept++
                    }
                }
            }
            val outMcp = outSettings.optJSONArray("mcpServers")
            if (outMcp != null) {
                val diskMcp = HashMap<String, JSONObject>()
                val dma = diskSettings.optJSONArray("mcpServers")
                if (dma != null) for (i in 0 until dma.length()) {
                    val o = dma.optJSONObject(i) ?: continue
                    if (!diskMcp.containsKey(o.optString("id"))) diskMcp[o.optString("id")] = o
                }
                for (i in 0 until outMcp.length()) {
                    val o = outMcp.optJSONObject(i) ?: continue
                    val ct = diskMcp[o.optString("id")]?.optString("headerValue") ?: continue
                    if (KeyVault.isEncrypted(ct) && KeyVault.decryptQuiet(ct) == null &&
                        o.optString("headerValue").isBlank()) {
                        o.put("headerValue", ct); kept++
                    }
                }
            }
        }
        return kept
    }

    /** A10: a heal re-read must not discard what the user typed while
     *  vault-locked. After the file state is applied, every non-blank
     *  pre-heal secret that differs from the healed value is merged back
     *  (provider keys appended, single-value secrets win, providers /
     *  client keys added while locked kept whole). Blank pre-heal values
     *  never overwrite — blank is what a failed decrypt looks like, not
     *  an edit. Returns true when anything changed (caller persists). */
    internal fun mergeReenteredAfterHeal(snapProv: List<Provider>,
                                        snapSettings: Settings): Boolean {
        var changed = false
        // P2-11: (providerId, oldKeys, newKeys) for every heal merge
        // that appended re-entered keys — onKeysEdited re-keys the
        // slot parks recorded while vault-locked (they used to stay
        // on whatever healed key occupied the slot).
        val keyEdits = ArrayList<Triple<String, List<String>, List<String>>>()
        synchronized(lock) {
            synchronized(providers) {
                // P2-11: deletions made while vault-locked stand.
                if (deletedWhileLocked.isNotEmpty()) {
                    val before = providers.size
                    providers.removeAll { it.id in deletedWhileLocked }
                    if (providers.size != before) changed = true
                    deletedWhileLocked.clear()
                }
                for (sp in snapProv) {
                    val live = providers.firstOrNull { it.id == sp.id }
                    if (live == null) {
                        if (sp.id.isNotEmpty()) {
                            providers.add(sp.deepCopy()); changed = true
                        }
                        continue
                    }
                    val oldKeys = synchronized(live) { ArrayList(live.keys) }
                    live.edit {
                        for (k in sp.validKeys())
                            if (k !in keys) { keys.add(k); changed = true }
                        for ((name, value) in sp.customHeaders)
                            if (value.isNotBlank() && customHeaders[name] != value) {
                                customHeaders[name] = value; changed = true
                            }
                        syncKeyUsage()
                    }
                    val newKeys = synchronized(live) { ArrayList(live.keys) }
                    if (newKeys != oldKeys)
                        keyEdits.add(Triple(live.id, oldKeys, newKeys))
                }
            }
            if (snapSettings.unifiedKey.isNotBlank() &&
                settings.unifiedKey != snapSettings.unifiedKey) {
                settings.unifiedKey = snapSettings.unifiedKey; changed = true
            }
            if (snapSettings.searchBraveKey.isNotBlank() &&
                settings.searchBraveKey != snapSettings.searchBraveKey) {
                settings.searchBraveKey = snapSettings.searchBraveKey; changed = true
            }
            if (snapSettings.searchTavilyKey.isNotBlank() &&
                settings.searchTavilyKey != snapSettings.searchTavilyKey) {
                settings.searchTavilyKey = snapSettings.searchTavilyKey; changed = true
            }
            if (snapSettings.searchSerperKey.isNotBlank() &&
                settings.searchSerperKey != snapSettings.searchSerperKey) {
                settings.searchSerperKey = snapSettings.searchSerperKey; changed = true
            }
            if (snapSettings.searchExaKey.isNotBlank() &&
                settings.searchExaKey != snapSettings.searchExaKey) {
                settings.searchExaKey = snapSettings.searchExaKey; changed = true
            }
            for (sk in snapSettings.clientKeys) {
                val live = settings.clientKeys.firstOrNull { it.id == sk.id }
                if (live == null) {
                    if (sk.id.isNotEmpty()) {
                        settings.clientKeys.add(ClientKey(sk.id, sk.name, sk.key,
                            sk.created, sk.enabled))
                        changed = true
                    }
                } else if (sk.key.isNotBlank() && live.key != sk.key) {
                    live.key = sk.key; changed = true
                }
            }
            for (sm in snapSettings.mcpServers) {
                val live = settings.mcpServers.firstOrNull { it.id == sm.id }
                if (live == null) {
                    if (sm.id.isNotEmpty()) {
                        settings.mcpServers.add(McpServer(sm.id, sm.name, sm.url,
                            sm.enabled, sm.headerName, sm.headerValue))
                        changed = true
                    }
                } else if (sm.headerValue.isNotBlank() &&
                    live.headerValue != sm.headerValue) {
                    live.headerValue = sm.headerValue; changed = true
                }
            }
        }
        for ((pid, ok, nk) in keyEdits) Router.onKeysEdited(pid, ok, nk)
        return changed
    }

    /** P0-1, testable: the whole config.json serialisation, exactly what
     *  flushNow publishes. Null means DO NOT WRITE: the load failed, the
     *  serialise threw, or any encrypted field (provider keys, the key
     *  list, search keys, unifiedKey, MCP auth headers) failed to encrypt
     *  — a keystore hiccup must never persist empty keys over the
     *  ciphertext already on disk. */
    internal fun buildConfigJson(provSnap: List<Provider>, folderSnap: List<Folder>,
                                 memSnap: List<MemKit.Entry>, chatSnap: List<Conversation>): String? {
        // A10: a vault-locked load no longer blocks saving forever. When
        // the user re-entered a key (or this config already carries a
        // previous merge save), serialise the in-memory config and
        // preserve the still-undecryptable old ciphertext verbatim (see
        // preserveUndecryptableSecrets). No re-entry, or a corrupt /
        // unreadable disk file, still refuses exactly as P0-2 requires.
        val lockedDisk: JSONObject? = if (configLoadFailed) {
            val disk = readDiskConfigForMerge() ?: return null
            if (!configReentryUnlocked && !hasReenteredSecret(provSnap, disk))
                return null
            disk
        } else null
        return try {
            KeyVault.resetEncFailTally()
            val cj = JSONObject()
            cj.put("providers", JSONArray(provSnap.map { it.toJson() }))
            cj.put("folders", JSONArray(folderSnap.map { it.toJson() }))
            cj.put("memories", JSONArray(memSnap.map { it.toJson() }))
            cj.put("settings", settings.toJson())
            // Wishlist item 3: per-model generation parameters.
            run {
                val mp = JSONObject()
                synchronized(modelParams) { for ((k, v) in modelParams) mp.put(k, v.toJson()) }
                cj.put("modelParams", mp)
            }
            val sj = JSONObject()
            for ((k, v) in stats) sj.put(k, v.toJson())
            cj.put("stats", sj)
            synchronized(events) {
                cj.put("events", JSONArray(events.takeLast(EVENT_CAP).map { it.toJson() }))
            }
            cj.put("seeded", seeded)
            synchronized(logLines) { cj.put("log", JSONArray(logLines)) }
            if (KeyVault.encFailTally() > 0) {
                TraceLog.log("vault", "config serialise ABORTED: a key failed to encrypt (P0-1)")
                null
            } else {
                if (lockedDisk != null) {
                    val kept = preserveUndecryptableSecrets(cj, lockedDisk)
                    // Explicit marker: this file is a vault-locked merge
                    // save; preserved entries above are undecryptable
                    // old ciphertext, kept verbatim on purpose (A10).
                    // The first save after a heal drops the marker.
                    cj.put("vaultLockedMerge", true)
                    configReentryUnlocked = true
                    TraceLog.log("store", "vault-locked config save: re-entered " +
                        "keys saved, " + kept + " undecryptable old " +
                        (if (kept == 1) "entry" else "entries") +
                        " preserved verbatim (A10)")
                }
                cj.toString()
            }
        } catch (e: Exception) {
            TraceLog.log("save", "config serialise FAILED: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
            null
        }
    }

    /** P0-1, test hook: the config load-failed flag's current state. */
    internal val configLoadFailedNow: Boolean get() = configLoadFailed

    /** Follow-up (Muse item 4): whether a flush still has unwritten state —
     *  the export refuses rather than backing up a stale pair. */
    internal fun dirtyPending(): Boolean = synchronized(lock) { configDirty || chatsDirty }
    /** Test hook (TestMain73/R1): is a flush currently scheduled? */
    internal fun flushScheduledForTest(): Boolean = synchronized(lock) { saveScheduled }

    /** Muse residual A4 (Dec 15): a backup must read config.json and
     *  chats.json as ONE generation — the export read the two files in two
     *  separate unlocked reads, so a flush (or log flush) landing between
     *  them published a backup mixing two generations. Both files are now
     *  read under the store lock, the same monitor every store write holds. */
    internal fun backupFileSnapshot(ctx: Context): Pair<String, String>? =
        backupSnapshot(File(ctx.filesDir, "config.json"), File(ctx.filesDir, "chats.json"))

    /** Muse residual A4, testable core (plain files, no Context needed).
     *  Null means a file is missing or unreadable. */
    internal fun backupSnapshot(cfgF: File, chatsF: File): Pair<String, String>? = synchronized(lock) {
        try {
            if (!cfgF.exists() || !chatsF.exists()) return@synchronized null
            Pair(cfgF.readText(), chatsF.readText())
        } catch (e: Exception) { null }
    }

    /** P0-1, test hook: clear the load-failed flags (what reload() does). */
    internal fun clearLoadFailFlags() {
        configLoadFailed = false; chatsLoadFailed = false; configReentryUnlocked = false
        clearLockedBaseline()  // Recheck P2-2
        healRetryGen.incrementAndGet()  // A10 r5: any live heal poller stands down
    }

    /** P0-1, testable: set the config load-failed flag when any stored key
     *  failed to decrypt since `before`. load() calls this right after
     *  parsing config.json, so a lost keystore (every value reads back as
     *  "") marks the load failed and the end-of-load save keeps the
     *  ciphertext on disk untouched. */
    internal fun checkVaultLoad(before: Int) {
        if (KeyVault.decryptFails.get() > before) {
            configLoadFailed = true
            configReentryUnlocked = false
            captureLockedBaseline()  // Recheck P2-2: deletion baseline
            TraceLog.log("store", "vault: a stored key failed to decrypt — config.json kept as-is (P0-1)")
            // Muse residual A10 r5 (Dec 15): the heal used to wait for a
            // later successful decrypt that normal chat flow never makes
            // (keys read back ""), so configLoadFailed blocked every
            // config write — even a re-entered key — until an unrelated
            // backup/TLS decrypt happened. A bounded poller now probes a
            // stored ciphertext until the keystore unlocks.
            startVaultHealRetry()
        }
        // Muse A10-r4 (Dec 15, Muse-verified P1): the OLD callback called
        // load(c) — which early-returns at `if (loaded)`, so the heal never
        // re-read anything and the r3 fix shipped inert. The callback now
        // runs the targeted config re-read below: the keys come back without
        // an app restart, and a failed re-read keeps the flag and the file
        // as-is.
        KeyVault.onVaultHealed = { reReadConfigAfterHeal() }
    }

    /** Muse A10-r4 (Dec 15): where the heal re-read finds config.json.
     *  Production resolves it from the load context; the JVM suite pins the
     *  file directly (no android Context on that surface). */
    internal var configLocator: () -> java.io.File? =
        { loadCtx?.let { c -> java.io.File(c.filesDir, "config.json") } }
    private val healReReading = java.util.concurrent.atomic.AtomicBoolean(false)

    // Muse residual A10 r5: proactive heal probing (see checkVaultLoad).
    private val healRetryGen = java.util.concurrent.atomic.AtomicInteger(0)
    private val healPolling = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var lastHealProbeMs = 0L

    /** Muse residual A10 r5, testable core: try to decrypt a ciphertext
     *  actually stored in config.json. Success fires KeyVault's heal
     *  signal (and the re-read is invoked directly too, in case the
     *  callback was already consumed by an earlier aborted attempt).
     *  Returns true when the config is recovered. A still-locked vault
     *  changes nothing: flag stays, file untouched. */
    internal fun probeVaultHeal(): Boolean {
        if (!configLoadFailed || !bootLoadDone) return !configLoadFailed
        val cf = configLocator() ?: return false
        if (!cf.exists() || cf.length() == 0L) return false
        val text = try { cf.readText() } catch (e: Exception) { return false }
        // Up to 8 distinct stored ciphertexts (a user prompt that merely
        // contains "enc1:..." must not mask the real keys behind it).
        val cts = Regex("enc1:[A-Za-z0-9+/=_\\-]+").findAll(text)
            .map { it.value }.distinct().take(8).toList()
        if (cts.isEmpty()) { reReadConfigAfterHeal(); return !configLoadFailed }
        for (ct in cts) {
            if (KeyVault.decryptRes(ct) is VaultRes.Ok) {
                reReadConfigAfterHeal()
                return !configLoadFailed
            }
        }
        return false
    }

    /** Muse residual A10 r5: bounded daemon poller — first probe after
     *  15 s (device unlock usually lands early), then every 30 s, at most
     *  40 attempts (~20 min). One AES probe per interval, only while the
     *  boot load is vault-locked; generation-guarded so clearing the flag
     *  (heal, reload, wipe) stands it down. save() re-arms it later. */
    internal fun startVaultHealRetry() {
        if (!healPolling.compareAndSet(false, true)) return
        val gen = healRetryGen.get()
        Thread {
            try {
                var attempt = 0
                while (attempt < 40 && configLoadFailed && healRetryGen.get() == gen) {
                    try { Thread.sleep(if (attempt == 0) 15_000L else 30_000L) }
                    catch (ie: InterruptedException) { return@Thread }
                    attempt++
                    if (!configLoadFailed || healRetryGen.get() != gen) break
                    if (probeVaultHeal()) break
                }
            } finally { healPolling.set(false) }
        }.apply { isDaemon = true; name = "lc-vault-heal" }.start()
    }

    /** Muse residual A10 r5: cheap save-path trigger — while vault-locked,
     *  a save (chat flow, a re-entered key) probes off-thread, throttled
     *  to once per 5 s, and re-arms the poller if its budget ran out. */
    private fun maybeProbeVaultHeal() {
        if (!configLoadFailed || !bootLoadDone) return
        val now = System.currentTimeMillis()
        if (now - lastHealProbeMs < 5_000L) return
        lastHealProbeMs = now
        startVaultHealRetry()
        Thread { try { probeVaultHeal() } catch (e: Exception) {} }
            .apply { isDaemon = true; name = "lc-vault-probe" }.start()
    }

    /** Muse A10-r4 (Dec 15, Muse-verified P1): the vault healed after a
     *  boot-locked load — re-read config.json NOW so the keys come back
     *  without an app restart. Targeted, not a full load(): chats.json is
     *  untouched and the boot init sequence (vault, TraceLog, Attachments,
     *  CatalogSync) does not re-run. Config-side state IS replaced from the
     *  file, then A10 merges back every non-blank secret the user
     *  re-entered while vault-locked (mergeReenteredAfterHeal) — a heal
     *  landing before the debounced merge save must not discard typed
     *  keys. (Non-secret edits from the locked window that never reached
     *  a merge save are still replaced by the file state.)
     *
     *  Safety: the file must parse; EVERY stored key must decrypt before
     *  anything is applied — a still-locked vault (or one regenerated under
     *  a new keystore key) aborts with the pre-read snapshot restored,
     *  configLoadFailed stays TRUE and the file is untouched (P0-1/P0-2
     *  intact). The swap runs under the store lock, so no flush or log
     *  flush can snapshot mid-swap. The heal fires at most once per fire
     *  (KeyVault clears the callback); checkVaultLoad re-wires it on every
     *  load. */
    internal fun reReadConfigAfterHeal() {
        if (!configLoadFailed) return
        if (!bootLoadDone) return
        if (!healReReading.compareAndSet(false, true)) return
        try {
            val cf = configLocator() ?: return
            if (!cf.exists() || cf.length() == 0L) return  // nothing to recover; the flag stays
            val j = try { JSONObject(cf.readText()) } catch (e: Exception) { return }
            // Pre-read snapshot — the abort path puts every collection back.
            // Muse residual A10 r5: folders/memories/stats were copied
            // outside any lock — a concurrent UI edit could throw CME here
            // and consume the one-shot heal callback. Copies now retry a
            // few times; a copy that still fails aborts this attempt with
            // the flag (and latch) intact for the next probe.
            fun <T> copyRetry(block: () -> T): T? {
                repeat(3) {
                    try { return block() }
                    catch (e: java.util.ConcurrentModificationException) {}
                }
                return null
            }
            val snapProv = synchronized(providers) { ArrayList(providers) }
            val snapFolders = copyRetry { ArrayList(folders) } ?: return
            val snapMems = copyRetry { ArrayList(memories) } ?: return
            val snapParams = synchronized(modelParams) { LinkedHashMap(modelParams) }
            val snapEvents = synchronized(events) { ArrayList(events) }
            val snapStats = copyRetry { HashMap(stats) } ?: return
            val snapSettings = settings
            // A10: deep copies for the post-heal merge — snapProv above
            // holds live references for the abort restore.
            val snapProvDeep = snapProv.map { it.deepCopy() }
            val snapSeeded = seeded
            val decFails0 = KeyVault.decryptFails.get()
            var threw = false
            try {
                synchronized(lock) {
                    synchronized(providers) { providers.clear() }
                    folders.clear(); memories.clear()
                    synchronized(modelParams) { modelParams.clear() }
                    stats.clear()
                    synchronized(events) { events.clear() }
                    applyConfigJson(j)
                }
            } catch (e: Exception) { threw = true }
            if (threw || KeyVault.decryptFails.get() > decFails0) {
                // A key still failed to decrypt (vault locked again, or the
                // keystore key was regenerated): restore the snapshot and
                // keep protecting the file.
                synchronized(lock) {
                    synchronized(providers) { providers.clear(); providers.addAll(snapProv) }
                    folders.clear(); folders.addAll(snapFolders)
                    memories.clear(); memories.addAll(snapMems)
                    synchronized(modelParams) { modelParams.clear(); modelParams.putAll(snapParams) }
                    stats.clear(); stats.putAll(snapStats)
                    synchronized(events) { events.clear(); events.addAll(snapEvents) }
                    settings = snapSettings
                    seeded = snapSeeded
                }
                TraceLog.log("store", "vault heal re-read ABORTED — a stored key still failed to decrypt; config kept as-is (P0-1)")
                return
            }
            // A10: merge re-entered secrets back before unblocking saves.
            val mergedEdits = mergeReenteredAfterHeal(snapProvDeep, snapSettings)
            // Recheck P2-2: entries deleted while vault-locked stay
            // deleted — the file state just applied still carried them.
            val deletionsApplied = applyLockedDeletions(snapProvDeep, snapSettings)
            clearLockedBaseline()
            configLoadFailed = false
            configReentryUnlocked = false
            // Muse residual A10 r5: stand the poller down and reset the
            // heal latch so a later lock/heal cycle can fire again.
            healRetryGen.incrementAndGet()
            KeyVault.clearHealLatch()
            TraceLog.log("store", "vault healed — config re-read ok (" + providers.size + " provider(s), keys decrypted; save unblocked)")
            // A10: persist the merged re-entered secrets (also drops any
            // vaultLockedMerge marker from the file).
            if (mergedEdits || deletionsApplied) save()
        } finally {
            healReReading.set(false)
        }
    }

    /** P0-1: the chats.json serialisation, extracted for the same abort
     *  guarantee (a failed serialise leaves the dirty flag set). */
    internal fun buildChatsJson(chatSnap: List<Conversation>): String? {
        if (chatsLoadFailed) return null
        return try { JSONArray(chatSnap.map { it.toJson() }).toString() }
        catch (e: Exception) { null }
    }

    internal fun atomicWrite(f: File, text: String) {
        // P0-2: a UNIQUE tmp name per write — two atomicWrites (a store
        // flush and a log flush) can no longer interleave on one shared
        // .tmp and publish a torn file. Callers still serialise on the
        // store lock; this keeps any future unlocked writer safe too.
        val tmp = File(f.parentFile, f.name + ".tmp" + System.nanoTime())
        // P0 v1.5.1: the old sequence wrote the text, then RE-OPENED the tmp
        // with a plain FileOutputStream to fsync it — and a plain open
        // TRUNCATES the file to zero bytes. Every save therefore renamed an
        // EMPTY file over config.json / chats.json (the v1.4.8 restart data
        // loss), and the next launch rotated the empty live file over the
        // good .bak too. Write through ONE stream: write, flush, fsync,
        // close — the file is never truncated after its content is written.
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                try { out.fd.sync() } catch (se: Exception) {}
            }
        } catch (e: Exception) {
            TraceLog.log("save", "atomicWrite " + f.name + " FAILED: " +
                e.javaClass.simpleName + ": " + (e.message ?: ""))
            throw e
        }
        // P2-5: sync the tmp before the rename (the stream above already
        // fsynced it) — a crash cannot leave a renamed-but-not-on-disk file
        // behind. The rename fallback copies OVER the live file (the target
        // is never deleted first), and only falls back to the old dance on
        // failure.
        if (!tmp.renameTo(f)) {
            // Recheck P2-5 (Dec 16): the old fallback copyTo(overwrite)
            // truncated the LIVE file in place (a crash mid-copy left a
            // torn store file), and when the copy threw it deleted the
            // live file and renamed with the result UNCHECKED — if that
            // rename also failed, atomicWrite returned normally, flushNow
            // cleared the dirty flag, and the store file was simply gone.
            // Now: the copy lands on a second tmp and renames over; the
            // delete+rename last resort is checked; ultimate failure
            // THROWS so flushNow keeps the dirty flag and retries with
            // backoff (the in-memory state is still whole).
            var landed = false
            val tmp2 = File(f.parentFile, f.name + ".tmp" + System.nanoTime())
            try {
                tmp.copyTo(tmp2, overwrite = false)
                java.io.FileOutputStream(tmp2, true).use { out ->
                    try { out.fd.sync() } catch (se: Exception) {}
                }
                landed = tmp2.renameTo(f)
            } catch (e: Exception) {
                TraceLog.log("save", "atomicWrite " + f.name + " copy fallback FAILED: " +
                    e.javaClass.simpleName + ": " + (e.message ?: ""))
            } finally {
                try { tmp2.delete() } catch (e: Exception) {}
            }
            if (!landed && f.delete() && tmp.renameTo(f)) landed = true
            if (landed) {
                try { tmp.delete() } catch (e: Exception) {}
            } else {
                TraceLog.log("save", "atomicWrite " + f.name +
                    " FAILED: rename and copy fallback both failed — live file kept, save will retry")
                throw java.io.IOException("atomicWrite failed for " + f.name)
            }
        }
    }

    /** Recheck P2-7 (Dec 16): the persisted log array inside the config
     *  text load() actually picked (live or .bak — see the merge call).
     *  Null/unparseable text = no persisted log. Internal for the suite. */
    internal fun cfgLogArray(pickedText: String?): JSONArray {
        if (pickedText == null) return JSONArray()
        return try {
            JSONObject(pickedText).optJSONArray("log") ?: JSONArray()
        } catch (e: Exception) { JSONArray() }
    }

    private fun ts(): String = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())

    /** Append one diagnostic line. P2-5: persisted on its OWN debounce — a
     *  log line used to mark BOTH store files dirty, so every log line
     *  scheduled a full config+chats rewrite. This flush touches only the
     *  log array inside config.json, never chats.json. */
    fun log(msg: String) {
        // batch-4 (item 16): Store.log reached the persisted config log
        // UNREDACTED — mask credential-shaped strings like every trace line.
        val line = ts() + " " + TraceLog.redact(msg)
        synchronized(logLines) {
            logLines.add(line)
            while (logLines.size > LOG_CAP) logLines.removeAt(0)
        }
        scheduleLogSave()
    }

    // Recheck P3 (Muse, Dec 16): internal (was private) so the JVM suite
    // can drive schedule -> flush -> heal -> schedule without a Context,
    // the same treatment rewriteLogNow/snapshotConversation already have.
    internal fun scheduleLogSave() {
        synchronized(lock) {
            if (logScheduled) return
            logScheduled = true
            saveExecutor.schedule({ flushLogNow() }, LOG_SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    internal fun flushLogNow() {
        // P0-2: the log flush's read-modify-write of config.json holds the
        // store lock for its WHOLE body — the same monitor flushNow holds
        // from its quiesced check through its writes. Unlocked, a log flush
        // that read the old file could publish it AFTER a flushNow that just
        // added a provider (silently reverting the config), interleave with
        // a restore/wipe, or race another atomicWrite onto the shared .tmp
        // file. Holding the lock serialises all three.
        synchronized(lock) {
            // Recheck P3 (Muse, Dec 16): logScheduled resets FIRST, under
            // the lock, so EVERY exit path clears it. It used to reset only
            // below the appCtx/configLoadFailed early returns, so a flush
            // that bailed (vault-locked boot) stranded logScheduled=true
            // and scheduleLogSave() no-opped forever — even after heal, the
            // config log never persisted again until process restart.
            // Lines logged while load-failed stay in memory; the next
            // log() after heal re-arms the debounce and they persist then.
            logScheduled = false
            val ctx = appCtx ?: return
            if (configLoadFailed) return  // P0-2: never overwrite a failed load
            if (quiesced) return
            try {
                rewriteLogNow(File(ctx.filesDir, "config.json"))
            } catch (e: Exception) {}
        }
    }

    /** Recheck P3, test hook: is a log flush currently scheduled? */
    internal fun logScheduledForTest(): Boolean = synchronized(lock) { logScheduled }

    /** Recheck P3, test hook: enter/leave the vault-locked-boot state
     *  (config load failed) without a Context or keystore. */
    internal fun setConfigLoadFailedForTest(v: Boolean) { configLoadFailed = v }

    /** P0-2, testable: the log flush's read-modify-write — read the CURRENT
     *  file, swap in the log array, write it back. Callers MUST hold the
     *  store lock, or this read-modify-write can revert a concurrent
     *  flushNow's mutation. */
    internal fun rewriteLogNow(f: File) {
        if (!f.exists()) return
        val j = JSONObject(f.readText())
        synchronized(logLines) { j.put("log", JSONArray(logLines)) }
        atomicWrite(f, j.toString())
    }

    /** Immediate file write for the crash handler (the process is dying).
     *  Muse residual C16 r2 (Dec 15): the crash text can carry a key-bearing
     *  URL or headers — it lands in crash.log REDACTED now, like every other
     *  trace line. */
    fun logNow(msg: String) {
        val ctx = appCtx ?: return
        try {
            File(ctx.filesDir, "crash.log").appendText("\n==== " + ts() + " ====\n" + TraceLog.redact(msg))
        } catch (e: Exception) {}
        synchronized(logLines) {
            logLines.add(ts() + " CRASH — full trace in crash.log")
            while (logLines.size > LOG_CAP) logLines.removeAt(0)
        }
    }

    /** P2-D#31: tail-read the last [keep] bytes of a file without pulling the
     *  whole thing into memory — Logs builds its screen on the UI thread. */
    internal fun tailRead(f: File, keep: Int): String {
        return try {
            val len = f.length()
            if (len <= 0) "" else {
                val start = if (len > keep) len - keep else 0L
                java.io.RandomAccessFile(f, "r").use { raf ->
                    raf.seek(start)
                    val b = ByteArray((len - start).toInt())
                    raf.readFully(b)
                    String(b, Charsets.UTF_8)
                }
            }
        } catch (e: Exception) { "" }
    }

    fun crashLog(): String {
        val ctx = appCtx ?: return ""
        return try {
            val f = File(ctx.filesDir, "crash.log")
            if (f.exists()) Store.tailRead(f, 8000) else ""
        } catch (e: Exception) { "" }
    }

    fun clearCrashLog() {
        val ctx = appCtx ?: return
        try { File(ctx.filesDir, "crash.log").delete() } catch (e: Exception) {}
    }

    /** v0.5.1: delegates to TraceLog — idempotent, and installed FIRST in
     *  MainActivity.onCreate, before Store.load, so a crash during load is
     *  recorded in debug.log + crash.log. Kept here so every Activity that
     *  calls Store.load() still gets the handler. */
    fun installCrashHandler() {
        TraceLog.installCrashHandler()
    }

    /** Stats entry for a provider, created on first use (thread-safe: the
     *  LAN server records from its own threads). */
    // P2-A: getOrPut on ConcurrentHashMap is check-then-act, not atomic —
    // two threads could each create a Stats and lose one. computeIfAbsent is.
    fun stat(id: String): Stats = stats.computeIfAbsent(id) { Stats() }

    fun provider(id: String): Provider? {
        // P1-33: snapshot walk — safe from any thread.
        for (p in providersSnapshot()) if (p.id == id) return p
        return null
    }

    /** batch-4 (item 2): a stable copy of the LAN client keys — the LAN
     *  thread used to copy the live list inside a try/catch, so a concurrent
     *  UI edit turned into an empty list and every LAN auth failed. */
    fun clientKeysSnapshot() = synchronized(lock) { settings.clientKeys.toList() }

    /** Muse residual C2: the UI's writes to the live per-client key list now
     *  run under the SAME store lock the LAN readers snapshot under — an
     *  unlocked add/removeAll could tear a concurrent snapshot. */
    fun editClientKeys(block: (MutableList<ClientKey>) -> Unit) {
        synchronized(lock) { block(settings.clientKeys) }
    }

    /** C17 r5: MCP server list snapshot/edit under the same store lock —
     *  TraceLog.extraSecrets used to toList() the live list unlocked, so
     *  a concurrent edit could CME mid-copy and drop every later secret
     *  source from the redaction. */
    fun mcpServersSnapshot() = synchronized(lock) { settings.mcpServers.toList() }

    fun editMcpServers(block: (MutableList<McpServer>) -> Unit) {
        synchronized(lock) { block(settings.mcpServers) }
    }

    fun defaultProvider(): Provider? {
        settings.defaultProviderId.let { if (it.isNotEmpty()) provider(it)?.let { p -> return p } }
        // batch-4 (item 2): the fallback walk used the LIVE list — a UI edit
        // from another thread could throw mid-walk. Walk the snapshot.
        return providersSnapshot().firstOrNull { it.enabled }
    }

    /** Resolved provider for a conversation: its own, else the app default. */
    fun effectiveProvider(c: Conversation): Provider? = provider(c.providerId) ?: defaultProvider()

    fun newConversation(folderId: String = ""): Conversation {
        val dp = defaultProvider()
        val c = Conversation(UUID.randomUUID().toString(), "", dp?.id ?: "", settings.defaultModel,
            System.currentTimeMillis(), System.currentTimeMillis())
        c.folderId = folderId
        chats.add(0, c)
        save()
        return c
    }

    fun touch(c: Conversation) {
        c.updatedAt = System.currentTimeMillis()
        // keep newest first
        chats.remove(c)
        chats.add(0, c)
    }
}
