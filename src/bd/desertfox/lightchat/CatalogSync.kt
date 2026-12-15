package bd.desertfox.lightchat

import android.content.Context
import java.io.File

/** v1.0.0: the FreeLLMAPI live catalog feed, synced into a local file.
 *  Feed: https://api.freellmapi.co/v1/latest — the signed monthly snapshot the
 *  desktop router pulls (free tier = monthly). We store the raw feed and parse
 *  it into chat-model rows for the Models tab and the Keys screen. Parsing
 *  itself lives in CatalogCore (pure, JVM-tested). */
object CatalogSync {
    const val FEED_URL = "https://api.freellmapi.co/v1/latest"
    const val AUTO_EVERY_MS = 30L * 24 * 3600 * 1000

    /** v1.2.4 item 17: a process-wide handle on the context so the vision
     *  check below can read the synced catalog without new plumbing. */
    @Volatile private var bootCtx: android.content.Context? = null
    @Volatile private var catCache: CatalogCore.Catalog? = null
    fun boot(c: android.content.Context) { bootCtx = c.applicationContext }

    fun parse(text: String) = CatalogCore.parse(text)

    /** P1-10: the parsed catalog lives here — sync() stores what it parsed
     *  and every lookup lazy-loads the synced file on first use, so the
     *  per-model context window is no longer dead code. Test seam: the JVM
     *  suite installs a fixture catalog directly. */
    internal fun acceptCatalog(c: CatalogCore.Catalog?) { catCache = c }

    /** The catalog to read: the cached one, else a one-time lazy load of the
     *  synced file (null when nothing was synced yet or no context). */
    /** P2-C: a failed load is remembered — the old code re-read and
     *  re-parsed the broken (or absent) file on EVERY request until a sync
     *  replaced it. */
    @Volatile private var catFailed = false
    private fun catalog(): CatalogCore.Catalog? {
        var c = catCache
        if (c == null && !catFailed) {
            val ctx = bootCtx ?: return null
            c = try { load(ctx) } catch (e: Exception) { null }
            if (c == null) catFailed = true else catCache = c
        }
        return c
    }

    /** P2-2: the synced catalog's context window for a model id, 0 when the
     *  model is not in the catalog (history then falls back to the 32k cap).
     *  P1-10: lazy-loads the synced catalog and matches ids the way isVision
     *  does (prefix before ':', case-insensitive) so a listed model is
     *  actually found. */
    /** P2-C: tolerant id match — exact id, "platform:model" (match the
     *  model part), or the legacy prefix-before-colon. When several entries
     *  share a short id, the one whose platform matches the id's prefix
     *  wins (the old first-match could pick the wrong platform's entry). */
    private fun entryFor(c: CatalogCore.Catalog, modelId: String): CatalogCore.Entry? {
        val low = modelId.lowercase()
        val ci = low.indexOf(':')
        val plat = if (ci >= 0) low.substring(0, ci) else ""
        // batch-4 (item 41): the colon's LEFT side is treated as a platform
        // only where a platform really is meant — the platform/model branch
        // now requires the entry's own platform to match, so a prefixed id
        // can no longer bind another platform's entry. The legacy suffix
        // form ("gpt-x:extra" → entry "gpt-x") stays a real match.
        val cands = c.entries.filter { e ->
            val mid = e.modelId.lowercase()
            if (mid == low) return@filter true
            if (ci < 0) return@filter false
            val model = low.substring(ci + 1)
            // P2-C#41: a bare model match bound ANY platform's entry — the
            // prefixed query "plat/model" could land on a different
            // platform's copy. Same-platform required now.
            if (mid == model) return@filter e.platform.lowercase() == plat
            if (mid == e.platform.lowercase() + "/" + model &&
                e.platform.lowercase() == plat) return@filter true
            // P2-C#41: the legacy "mid == plat" clause (matching a QUERY
            // platform as a model id) is gone — it bound the wrong row.
            false
        }
        // P2-C#41 revision: the legacy suffix form ("gpt-x:extra" → entry
        // "gpt-x") stays a real match — but only as a last resort, after the
        // exact and platform:model forms, so a query whose left side names a
        // real platform can no longer override that platform's own entry.
        if (cands.isEmpty() && ci >= 0) {
            // C41 r3: the legacy suffix fallback must not bind a different
            // KNOWN platform's entry — entries anthropic/"openai" +
            // openai/"gpt-y" with the query "openai:gpt-x" used to return
            // anthropic's "openai" with no platform check. When the query's
            // left side names a platform the catalog actually lists, only a
            // same-platform legacy entry may answer; the legacy form keeps
            // working when the left side is not a known platform.
            val legacy = c.entries.firstOrNull { it.modelId.lowercase() == plat }
            val known = c.entries.any { it.platform.lowercase() == plat }
            if (legacy != null && (!known || legacy.platform.lowercase() == plat))
                return legacy
            return null
        }
        if (cands.size <= 1) return cands.firstOrNull()
        if (ci >= 0) return cands.firstOrNull { it.platform.lowercase() == plat } ?: cands.first()
        return cands.first()
    }

    fun contextWindowOf(modelId: String): Long {
        val c = catalog() ?: return 0L
        return entryFor(c, modelId)?.contextWindow ?: 0L
    }

    fun file(ctx: Context) = File(ctx.filesDir, "catalog.json")

    fun load(ctx: Context): CatalogCore.Catalog? {
        return try {
            val f = file(ctx)
            // P2-C: the sync feed is capped at 4 MB — a bloated or corrupt
            // file on disk gets the same ceiling instead of a whole-file read.
            if (f.length() > 4L * 1024 * 1024) return null
            CatalogCore.parse(f.readText())
        } catch (e: Exception) { null }
    }

    /** P1-6: the catalog is replaced atomically — a half-written feed must
     *  never become the live file the Models tab loads. */
    /** P2-C: reports success, uses a unique tmp name (two writers sharing
     *  one "catalog.json.tmp" raced — one rename stole the other's file)
     *  and cleans up its own tmp on failure. */
    fun saveRaw(ctx: Context, text: String): Boolean {
        var tmp: File? = null
        try {
            tmp = File(ctx.filesDir, "catalog.json.tmp" + System.nanoTime())
            tmp.writeText(text)
            if (tmp.renameTo(file(ctx))) { catFailed = false; return true }
            Store.log("catalog save: rename failed — previous catalog kept")
            try { tmp.delete() } catch (e2: Exception) {}
            return false
        } catch (e: Exception) {
            try { tmp?.delete() } catch (e2: Exception) {}
            return false
        }
    }

    /** Downloads the feed and saves it raw; returns a summary line for the UI.
     *  P2-C#40: manual and auto sync share ONE guard — a second sync cannot run
     *  while one is in flight, whichever path started it. */
    fun sync(ctx: Context): String {
        if (!syncing.compareAndSet(false, true)) return "Sync already running"
        return try {
            // P1-6: the shared client instead of a fresh OkHttpClient per sync
            // (a new pool/thread-per-call is exactly what we removed elsewhere).
            val client = ChatClient.sharedClient()
            val req = okhttp3.Request.Builder().url(FEED_URL).build()
            val call = client.newCall(req)
            call.timeout().timeout(90_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
            call.execute().use { resp ->
                if (!resp.isSuccessful) return "Sync failed: HTTP " + resp.code
                // P1-13: the catalog feed now has a cap like every other
                // fetch, applied DURING the read. 4 MB: the real feed is
                // well under 1 MB; anything above it is not a catalog.
                val body = Net.cappedString(resp, 4 * 1024 * 1024)
                    ?: return "Sync failed: response over the 4 MB cap"
                val c = CatalogCore.parse(body) ?: return "Sync failed: unreadable catalog"
                // P2-C: a failed save used to report "Synced" — the next
                // launch would load the OLD file while the summary claimed
                // new data. catCache still holds the fresh parse in memory.
                val saved = saveRaw(ctx, body)
                if (!saved) "Sync failed: the catalog could not be saved"
                else {
                    catCache = c  // P2-C#40: only a persisted sync owns the cache
                    "Synced v" + c.version + " — " + c.modelCount + " models, " +
                        c.platformCount + " providers"
                }
            }
        } catch (e: Exception) {
            "Sync failed: " + (e.message ?: e.javaClass.simpleName)
        } finally { syncing.set(false) }
    }

    /** Monthly auto-sync: at most once every 30 days, background thread. */
    /** P2-11: one sync at a time, and a failed cold-start sync backs off
     *  30 minutes instead of retrying on every cold start. */
    private val syncing = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var lastFailAt = 0L
    private const val RETRY_AFTER_MS = 30 * 60_000L

    fun maybeAuto(ctx: Context) {
        try {
            if (file(ctx).exists() &&
                System.currentTimeMillis() - Store.settings.catalogSyncedAt < AUTO_EVERY_MS) return
            if (System.currentTimeMillis() - lastFailAt < RETRY_AFTER_MS) return
            Thread {
                try {
                    val msg = sync(ctx)
                    when {
                        // Muse residual C5: "Sync already running" is another
                        // sync finishing its work, not a failure — it must not
                        // trip the 30-minute cold-start backoff. The live sync
                        // bumps catalogSyncedAt itself when it succeeds.
                        msg.startsWith("Sync already") -> {}
                        msg.startsWith("Sync failed") ->
                            lastFailAt = System.currentTimeMillis()
                        else -> {
                            Store.settings.catalogSyncedAt = System.currentTimeMillis()
                            Store.save()
                        }
                    }
                    Store.log("catalog sync: " + msg)
                } catch (e: Exception) { Store.log("catalog sync: " + (e.message ?: "failed")) }
            }.apply { name = "catalog-sync"; isDaemon = true }.start()
        } catch (e: Exception) {}
    }

    /** Vision capability for a model id: the synced catalog's supportsVision
     *  flag when the model is listed there, else a name heuristic. Drives the
     *  scanned-PDF page-image path (item 17). */
    fun isVision(modelId: String): Boolean {
        val cat = catalog() ?: return heuristic(modelId)
        return entryFor(cat, modelId)?.vision ?: heuristic(modelId)
    }

    private fun heuristic(modelId: String): Boolean {
        val m = modelId.lowercase()
        for (h in VISION_HINTS) if (m.contains(h)) return true
        return false
    }

    private val VISION_HINTS = arrayOf(
        "vision", "vlm", "-vl", "vl-", "4o", "omni", "gpt-4.1", "gpt-4-turbo", "gpt-5",
        "o3", "o4-", "gemini", "claude", "llava", "pixtral", "moondream", "internvl",
        "minicpm-v", "glm-4v", "qwen-vl", "qwen2-vl", "qwen2.5-vl", "qwen3-vl",
        "llama-3.2", "gemma-3", "molmo", "phi-3-vision", "phi-4-multimodal",
        "deepseek-vl", "janus", "idefics", "paligemma", "cogvlm", "fuyu", "kimi-vl",
        "hunyuan-vision", "step-1v", "doubao-1.5-vision", "ernie-4.5-vl")
}
