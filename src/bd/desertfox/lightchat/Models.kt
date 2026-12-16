package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject

/** Single source of truth for the app version.
 *  build.sh must be kept in sync (aapt2 link --version-code/--version-name);
 *  ChatClient.USER_AGENT and the Settings About line read this constant. */
object BuildInfo {
    const val VERSION_NAME = "1.5.2"
    const val VERSION_CODE = 67
}

class Provider(
    val id: String,
    var name: String,
    var baseUrl: String,
    apiKey: String,
    val models: MutableList<String> = ArrayList(),
    var enabled: Boolean = true,
    /** ids the user whitelisted; empty set = every model allowed */
    val allowed: MutableSet<String> = HashSet(),
    /** extra headers sent on every request for this provider, e.g. HTTP-Referer / X-Title */
    val customHeaders: MutableMap<String, String> = LinkedHashMap(),
    /** v1.2.6 item 23: agent client identity preset for this provider
     *  ("", "opencode", "codex", "claude-code") — relays that refuse generic
     *  API clients get the chosen client's headers and prompt signature. */
    var agentMode: String = "",
    /** v0.9.0: lower = earlier in the auto-routing chain (FreeLLMAPI-style priority). */
    var priority: Int = 0,
    /** v0.9.0: free-tier daily request quota; 0 = untracked. Reset each UTC day. */
    var dailyLimit: Int = 0,
    var dailyUsed: Int = 0,
    var dailyDay: String = ""
) {
    /** v1.2.0: several keys on one provider (same base URL) — quota stacks
     *  across keys and the router rotates to the next key when one is
     *  refused (rate limit, daily quota or a dead key). */
    val keys: MutableList<String> = ArrayList()
    /** v1.2.0: per-key daily usage, parallel to keys (keyUsed[i] counts key i). */
    val keyUsed: MutableList<Int> = ArrayList()
    val keyDay: MutableList<String> = ArrayList()
    /** v1.2.3: optional per-key label ("which account is this key from"),
     *  parallel to keys; null when a key has no label. */
    val keyLabels: MutableList<String?> = ArrayList()
    /** P2-C#26: the last key slot the router used, persisted so rotation
     *  does not restart from slot 0 after a restart. -1 = unset. */
    var keyCursorIdx: Int = -1

    /** First key — every existing caller keeps working unchanged. */
    var apiKey: String
        get() = keys.firstOrNull() ?: ""
        set(v) { if (keys.isEmpty()) keys.add(v) else keys[0] = v }

    init {
        keys.add(apiKey)
        keyUsed.add(0)
        keyDay.add("")
    }

    /** Non-blank keys only; blank entries are never sent. */
    fun validKeys(): List<String> = keys.filter { it.isNotBlank() }

    /** P1-33: an independent copy for read-only snapshots — field writes on
     *  the copy never reach the live provider and vice versa. */
    fun deepCopy(): Provider {
        // P1-33 r2: collection copies under the lock, keyCursorIdx copied.
        // A33 r2: the SCALARS were read before the lock (name/baseUrl/
        // enabled/... could mix pre- and post-edit values) and the editor
        // wrote name/baseUrl without holding it. Construction now happens
        // inside synchronized(this), and the editor's save lands every
        // field inside edit { } under the same monitor.
        return synchronized(this) {
            val c = Provider(id, name, baseUrl, "", ArrayList(), enabled,
                HashSet(), LinkedHashMap(), agentMode, priority,
                dailyLimit, dailyUsed, dailyDay)
            c.models.addAll(models)
            c.allowed.addAll(allowed)
            c.customHeaders.putAll(customHeaders)
            // the ctor seeds one empty key row — drop it before copying
            c.keys.clear(); c.keyUsed.clear(); c.keyDay.clear(); c.keyLabels.clear()
            c.keys.addAll(keys)
            c.keyUsed.addAll(keyUsed)
            c.keyDay.addAll(keyDay)
            c.keyLabels.addAll(keyLabels)
            c.keyCursorIdx = keyCursorIdx
            c
        }
    }

    /** C2 (Muse, Dec 15): every writer of a live provider's collections takes
     *  the SAME monitor deepCopy() reads under — the UI's clear/addAll used
     *  to run unlocked, so a live chat could observe a half-mutated
     *  model/key list. */
    fun edit(block: Provider.() -> Unit) { synchronized(this) { block() } }

    /** Keep the parallel usage lists in step after keys are added or removed. */
    fun syncKeyUsage() {
        while (keyUsed.size < keys.size) keyUsed.add(0)
        while (keyDay.size < keys.size) keyDay.add("")
        while (keyLabels.size < keys.size) keyLabels.add(null)
        while (keyUsed.size > keys.size) keyUsed.removeAt(keyUsed.size - 1)
        while (keyDay.size > keys.size) keyDay.removeAt(keyDay.size - 1)
        while (keyLabels.size > keys.size) keyLabels.removeAt(keyLabels.size - 1)
    }

    fun toJson(): JSONObject = synchronized(this) {
        // C2 r4 (owner residue, Dec 16): toJson read keys/models/
        // allowed/customHeaders unlocked — Store.save() from any thread
        // racing edit{} could CME or persist a torn list. The whole
        // serialise reads under the provider monitor now.
        val o = JSONObject()
        o.put("id", id)
        o.put("name", name)
        o.put("baseUrl", baseUrl)
        o.put("apiKey", KeyVault.encrypt(apiKey))
        o.put("keys", JSONArray(keys.map { KeyVault.encrypt(it) }))
        o.put("keyLabels", JSONArray(keyLabels))
        o.put("enabled", enabled)
        o.put("models", JSONArray(models))
        o.put("allowed", JSONArray(allowed.toList()))
        // P2-A: custom header values can carry auth tokens — encrypted like
        // provider keys now, not stored/exported in the clear (legacy
        // plaintext values still load: decrypt passes non-enc1 values through).
        o.put("customHeaders", JSONObject(customHeaders.mapValues { KeyVault.encrypt(it.value) }))
        o.put("agentMode", agentMode)
        o.put("priority", priority)
        o.put("dailyLimit", dailyLimit)
        o.put("dailyUsed", dailyUsed)
        o.put("dailyDay", dailyDay)
        // P0-5: the per-key usage counters MUST persist. from() has read
        // them since v1.2.0, but toJson never wrote them — every restart
        // reset keyUsed/keyDay while dailyDay stayed on today, so an
        // exhausted key was hammered again immediately (429/ban risk) and a
        // restart acted as a quota-reset button.
        o.put("keyUsed", JSONArray(keyUsed))
        o.put("keyDay", JSONArray(keyDay))
        // P2-C#26: cursor persistence rides the same arrays.
        o.put("keyCursor", keyCursorIdx)
        o
    }

    companion object {
        fun from(j: JSONObject): Provider {
            // P2-7 (recheck part 3): restored model lists are deduped
            // and capped like fetched ones (500); keys capped at 128
            // with a linear dedupe (contains-in-loop was quadratic).
            val l = ArrayList<String>()
            val seenModels = HashSet<String>()
            val a = j.optJSONArray("models")
            if (a != null) for (i in 0 until a.length()) {
                if (l.size >= 500) break
                val s = a.optString(i)
                if (s.isNotEmpty() && seenModels.add(s)) l.add(s)
            }
            val allowed = HashSet<String>()
            val al = j.optJSONArray("allowed")
            if (al != null) for (i in 0 until al.length()) {
                val s = al.optString(i)
                if (s.isNotEmpty()) allowed.add(s)
            }
            // Old config.json files have no "customHeaders" — they load as empty.
            val headers = LinkedHashMap<String, String>()
            val ch = j.optJSONObject("customHeaders")
            if (ch != null) {
                val keys = ch.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    // P2-A: values are encrypted at rest/export now.
                    headers[k] = KeyVault.decrypt(ch.optString(k))
                }
            }
            // v1.2.0: the key list loads from "keys"; old configs fall back
            // to the single "apiKey" field. Blank rows are dropped.
            val keys = ArrayList<String>()
            val seenKeys = HashSet<String>()
            val ka = j.optJSONArray("keys")
            if (ka != null) for (i in 0 until ka.length()) {
                if (keys.size >= 128) break
                val s = KeyVault.decrypt(ka.optString(i))
                if (s.isNotBlank() && seenKeys.add(s)) keys.add(s)
            }
            val legacy = KeyVault.decrypt(j.optString("apiKey"))
            if (keys.isEmpty() && legacy.isNotBlank()) keys.add(legacy)
            val used = ArrayList<Int>()
            val ua = j.optJSONArray("keyUsed")
            if (ua != null) for (i in 0 until ua.length()) used.add(ua.optInt(i, 0))
            val day = ArrayList<String>()
            val da = j.optJSONArray("keyDay")
            if (da != null) for (i in 0 until da.length()) day.add(da.optString(i))
            // v1.2.3: "keyLabels" is optional — old configs load unlabeled.
            val labels = ArrayList<String?>()
            val la = j.optJSONArray("keyLabels")
            if (la != null) for (i in 0 until la.length())
                labels.add(if (la.isNull(i)) null else la.optString(i))
            val p = Provider(j.optString("id"), j.optString("name"), j.optString("baseUrl"),
                if (keys.isEmpty()) legacy else keys[0], l, j.optBoolean("enabled", true), allowed, headers, j.optString("agentMode", ""), j.optInt("priority", 0), j.optInt("dailyLimit", 0), j.optInt("dailyUsed", 0), j.optString("dailyDay", ""))
            for (i in 1 until keys.size) if (!p.keys.contains(keys[i])) p.keys.add(keys[i])
            // P0-5: size the usage lists to the LOADED key count first —
            // the constructor only knows the single apiKey, and a stored
            // keyUsed/keyDay longer than that crashed ArrayList.set here
            // (latent until toJson started writing the arrays).
            // P1-46: labels/usage must stay aligned with the FILTERED keys —
            // the blank/dup drop compacts the list, so every per-key list is
            // re-indexed through the ORIGINAL positions that survived.
            val origIdx = ArrayList<Int>()
            if (ka != null) {
                val seenK = HashSet<String>()
                for (i in 0 until ka.length()) {
                    val sk = KeyVault.decrypt(ka.optString(i))
                    if (sk.isNotBlank() && seenK.add(sk)) origIdx.add(i)
                }
            }
            p.keyUsed.clear(); p.keyDay.clear(); p.keyLabels.clear()
            for (oi in origIdx) {
                p.keyUsed.add(used.getOrNull(oi) ?: 0)
                p.keyDay.add(day.getOrNull(oi) ?: "")
                p.keyLabels.add(labels.getOrNull(oi))
            }
            // P1-46: seed every per-key list to the key count — a legacy
            // single-key provider (no "keys" array) used to load with an
            // EMPTY label list while keys.size == 1.
            while (p.keyUsed.size < p.keys.size) p.keyUsed.add(0)
            while (p.keyDay.size < p.keys.size) p.keyDay.add("")
            while (p.keyLabels.size < p.keys.size) p.keyLabels.add(null)
            p.keyCursorIdx = j.optInt("keyCursor", -1)
            p.syncKeyUsage()
            return p
        }
    }
}

/** kind: image | text | binary | pdf | docx; path is a file name inside the attachments folder. */
class Att(val id: String, val name: String, val mime: String, val path: String,
          val size: Long, val kind: String) {
    /** v1.2.4 item 17: rendered page images of a scanned PDF (file names in
     *  the attachments folder), persisted so they survive restarts. */
    val pagePaths: MutableList<String> = ArrayList()
    var totalPages: Int = 0
    /** Transient: true once page images were actually attached for a send —
     *  lets the send loop retry without them when a provider rejects images. */
    var sentPages: Boolean = false
    fun toJson(): JSONObject {
        val o = JSONObject()
            .put("id", id).put("name", name).put("mime", mime)
            .put("path", path).put("size", size).put("kind", kind)
        if (pagePaths.isNotEmpty()) {
            val a = JSONArray()
            for (p in pagePaths) a.put(p)
            o.put("pages", a)
            if (totalPages > 0) o.put("pagesTotal", totalPages)
        }
        return o
    }

    companion object {
        fun from(j: JSONObject): Att {
            val a = Att(j.optString("id"), j.optString("name"),
                j.optString("mime"), j.optString("path"), j.optLong("size"),
                j.optString("kind", "binary"))
            val pa = j.optJSONArray("pages")
            if (pa != null) for (i in 0 until pa.length()) {
                val x = pa.optString(i)
                if (x.isNotEmpty()) a.pagePaths.add(x)
            }
            a.totalPages = j.optInt("pagesTotal", 0)
            return a
        }
    }
}

/** role: user / assistant in history; note / error are UI-only and never persisted or sent. */
class Msg(val role: String, var content: String, val ts: Long, var tokens: Int = 0,
          val atts: MutableList<Att> = ArrayList(),
          /** v1.3.11 item 49: true while this reply is an interrupted partial
           *  fragment kept by failStream — a retry must replace it, not append
           *  a second copy of the same answer below it. */
          var partial: Boolean = false) {
    /** DeepThink: the model's reasoning text, kept OUT of every request —
     *  historyJson() sends content only. Empty when the model sends none. */
    var thinking: String = ""
    /** v1.2.1: web-search sources for this message, one "title<US>url" per
     *  entry — makes the [1]-style citations in the text tappable. */
    val srcs: MutableList<String> = ArrayList()
    /** Wishlist item 6: set on a user message sent while offline; flushOutbox
     *  clears it and streams the reply when connectivity returns. */
    var queued: Boolean = false
    /** P2-E r2: an armed Deep Research one-shot rides the queued message —
     *  flushOutbox consumes it when the flush actually streams, and it
     *  survives process death with the chat. */
    var deepArm: Boolean = false
    /** DeepThink UI state, in memory only: null = follow the auto rule
     *  (expanded while thinking streams, collapsed once the answer starts). */
    var thinkOpen: Boolean? = null
    /** DeepThink: seconds from the first thinking piece to the first answer
     *  piece (or to stream end). 0 = not timed. In memory only. */
    var thinkSecs: Int = 0
    /** Phase B (d): a note's tool-call card — JSON array of {n,a,ok,r}
     *  (wire name, args summary, gate allowed, capped result). Persisted
     *  with the note; never sent back as history. Blank = no card. */
    var toolCalls: String = ""
    /** P2 fork-only: a FINISHED reply's tool cards fold into one "N tools
     *  used" row above the answer (tap to expand); a LIVE note — created
     *  while its reply is still streaming — starts expanded so the cards
     *  stay visible while the tools run. Persisted notes load collapsed
     *  (the default), so old chats collapse on next open too. */
    @Volatile var collapsed: Boolean = true
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("role", role)
        o.put("content", content)
        o.put("ts", ts)
        if (tokens > 0) o.put("tokens", tokens)
        if (srcs.isNotEmpty()) {
            val s = JSONArray()
            for (x in srcs) s.put(x)
            o.put("srcs", s)
        }
        if (atts.isNotEmpty()) {
            val a = JSONArray()
            for (at in atts) a.put(at.toJson())
            o.put("atts", a)
        }
        if (queued) o.put("queued", true)
        if (partial) o.put("partial", true)
        // P2-E r2: persisted with the queued row, never sent as history.
        if (deepArm) o.put("deepArm", true)
        // DeepThink: persisted, but never sent back as history.
        if (thinking.isNotEmpty()) o.put("thinking", thinking)
        // Phase B (d): persisted, but never sent back as history.
        if (toolCalls.isNotEmpty()) o.put("tc", toolCalls)
        return o
    }

    companion object {
        fun from(j: JSONObject): Msg {
            val m = Msg(j.optString("role"), j.optString("content"),
                j.optLong("ts"), j.optInt("tokens", 0))
            m.queued = j.optBoolean("queued", false)
            m.partial = j.optBoolean("partial", false)
            // P2-E r2: old files without the field load as false.
            m.deepArm = j.optBoolean("deepArm", false)
            // DeepThink: old chats.json files without the field load as "".
            m.thinking = j.optString("thinking", "")
            // Phase B (d): old files without a tool-call card load as "".
            m.toolCalls = j.optString("tc", "")
            val aa = j.optJSONArray("atts")
            // P0-2: one bad attachment entry must not kill the whole message.
            if (aa != null) for (i in 0 until aa.length()) {
                try { m.atts.add(Att.from(aa.getJSONObject(i))) } catch (e: Exception) {}
            }
            val sa = j.optJSONArray("srcs")
            if (sa != null) for (i in 0 until sa.length()) {
                val x = sa.optString(i)
                if (x.isNotEmpty()) m.srcs.add(x)
            }
            return m
        }
    }
}

/** A folder (project) that groups chats in the sidebar. Chats keep their
 *  folderId; deleting a folder only unfiles its chats, never deletes them. */
class Folder(val id: String, var name: String) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name)

    companion object {
        fun from(j: JSONObject) = Folder(j.optString("id"), j.optString("name"))
    }
}

class Conversation(
    val id: String,
    var title: String,
    var providerId: String,
    var modelId: String,
    val createdAt: Long,
    var updatedAt: Long,
    val messages: MutableList<Msg> = ArrayList(),
    var folderId: String = "",
    /** v1.2.10 item 2: pinned chats hold a section at the top of the sidebar. */
    var pinned: Boolean = false,
    /** Wishlist item 34: rolling context-compression state. compSummary is
     *  the latest LLM summary of the older turns; compThrough is how many
     *  leading chat messages it covers (-1 = no summary yet). */
    var compSummary: String = "",
    var compThrough: Int = -1,
    /** v1.4.6 item 70: epoch ms until which a failed compaction summary is
     *  NOT retried (10-minute backoff — with a dead primary the old code
     *  paid one dead call per message while the history kept growing).
     *  0 = no backoff. */
    var compRetryAt: Long = 0,
    /** v1.4.0: the "provider / model" that last served this chat's reply,
     *  shown as the last-reply subtitle in the model picker. */
    var lastServedModel: String = "",
    // P2-16: "providerId|model" of the row that served this chat's last
    // reply — pair-keyed, unlike the display string above.
    var lastServedKey: String = ""
) {
    // Muse residual C22 r2 (Dec 15): whether the last served row SWITCHED
    // away from the first-tried model — per-conversation like the served
    // strings, so a concurrent LAN completion's value can't leak into this
    // chat's toolbar note. Transient (not persisted).
    var lastServedSwitched: Boolean = false
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("title", title)
        o.put("providerId", providerId)
        o.put("modelId", modelId)
        o.put("createdAt", createdAt)
        o.put("updatedAt", updatedAt)
        o.put("folderId", folderId)
        o.put("pinned", pinned)
        // Wishlist item 34: compaction state — written only when set, so
        // old chats.json files and fresh chats stay byte-identical in shape.
        if (compSummary.isNotEmpty()) o.put("compSummary", compSummary)
        if (compThrough >= 0) o.put("compThrough", compThrough)
        if (compRetryAt > 0) o.put("compRetryAt", compRetryAt)
        if (lastServedModel.isNotEmpty()) o.put("lastServedModel", lastServedModel)
        if (lastServedKey.isNotEmpty()) o.put("lastServedKey", lastServedKey)
        val a = JSONArray()
        // P1-7: blank assistant placeholders (streaming that never produced
        // text, or a stream interrupted before any text) are never persisted.
        // P1 round-3 (Muse): tool-call cards and search notes are Msg("note")
        // rows — the old filter dropped them, so a finished tool round or a
        // web search vanished from history on restart while its reply
        // survived. Notes persist now; a reloaded note loads collapsed (the
        // default) and its toolCalls card rides Msg "tc" as before.
        for (m in messages) if (m.role == "user" || m.role == "assistant" || m.role == "note") {
            // P1-47: a blank assistant row that still carries thinking,
            // sources or attachments IS data — only a fully empty placeholder
            // is skipped (a thinking-only partial used to vanish on save).
            if (m.role == "assistant" && m.content.isBlank() && m.thinking.isBlank() &&
                m.srcs.isEmpty() && m.atts.isEmpty()) continue
            a.put(m.toJson())
        }
        o.put("messages", a)
        return o
    }

    companion object {
        fun from(j: JSONObject): Conversation {
            val l = ArrayList<Msg>()
            val a = j.optJSONArray("messages")
            // P0-2: one corrupt message must not kill the whole conversation.
            if (a != null) for (i in 0 until a.length()) {
                try { l.add(Msg.from(a.getJSONObject(i))) } catch (e: Exception) {}
            }
            val c = Conversation(j.optString("id"), j.optString("title"), j.optString("providerId"),
                j.optString("modelId"), j.optLong("createdAt"), j.optLong("updatedAt"), l)
            // Old chats.json files have no "folderId" — they load as unfiled.
            c.folderId = j.optString("folderId", "")
            // v1.2.10 item 2: old chats.json files have no "pinned" — false.
            c.pinned = j.optBoolean("pinned", false)
            // Wishlist item 34: old chats.json files have no compaction state.
            c.compSummary = j.optString("compSummary", "")
            c.compThrough = j.optInt("compThrough", -1)
            c.compRetryAt = j.optLong("compRetryAt", 0L)
            c.lastServedModel = j.optString("lastServedModel", "")
            c.lastServedKey = j.optString("lastServedKey", "")
            return c
        }
    }
}

/** v0.9.0: per-provider routing stats. Failures = attempts - successes. */
class Stats(var attempts: Int = 0, var successes: Int = 0, var tokens: Int = 0,
            /** v1.0.0: rolling average request latency in ms, for the speed routing axis. */
            var latMs: Long = 0,
            /** v1.4.0 routing: when this record was last written. 0 = never
             *  used, which never decays. */
            var lastTouched: Long = 0) {
    fun touch(now: Long = System.currentTimeMillis()) { lastTouched = now }

    // C22: these counters are written from several threads (the chat UI's
    // network worker, LAN server threads) — plain increments used to lose
    // updates when two streams raced. Every mutation goes through these
    // synchronized helpers; reads stay plain (a scoring snapshot).
    /** One upstream attempt ran (outcome still unknown). */
    @Synchronized fun addAttempt() { attempts++; touch() }
    /** One attempt completed successfully. tokensEst 0 = no token figure (a
     *  tool round); lat 0 = leave the rolling latency alone. */
    @Synchronized fun addSuccess(tokensEst: Int, lat: Long) {
        successes++
        if (tokensEst > 0) tokens += tokensEst
        if (lat > 0L) latMs = if (latMs == 0L) lat else (latMs + lat) / 2
        touch()
    }
    /** v1.4.0 routing (finding: cumulative stats with no decay): a provider's
     *  history used to weigh forever, so a week-old failure streak kept
     *  outranking a provider that has been fine lately. For scoring only, the
     *  record halves for every full day it sat untouched; the stored totals
     *  are never mutated. lastTouched 0 (fresh or hand-built in tests) never
     *  decays. */
    fun decayed(now: Long = System.currentTimeMillis()): Stats {
        if (lastTouched == 0L) return this
        var days = (now - lastTouched) / 86_400_000L
        if (days <= 0) return this
        var a = attempts; var s = successes
        while (days > 0 && (a > 0 || s > 0)) { a /= 2; s /= 2; days-- }
        if (a == attempts && s == successes) return this
        return Stats(a, s, tokens, latMs)
    }
    fun toJson(): JSONObject = JSONObject().put("a", attempts).put("s", successes)
        .put("t", tokens).put("l", latMs).put("w", lastTouched)
    companion object {
        fun from(j: JSONObject) = Stats(j.optInt("a"), j.optInt("s"), j.optInt("t"), j.optLong("l"))
            .also { it.lastTouched = j.optLong("w") }
    }
}

/** v1.3.12 screenshot §10.5: one recorded model request. A rolling event log
 *  (newest EVENT_CAP kept) powers the per-model analytics table, the
 *  Today/7d/All ranges and the failures list — the legacy Stats totals stay
 *  untouched for routing. */
class UsageEvent(val ts: Long, val providerId: String, val model: String,
                 val ok: Boolean, val tokens: Int, val latMs: Long,
                 val err: String = "") {
    fun toJson(): JSONObject = JSONObject().put("ts", ts).put("p", providerId)
        .put("m", model).put("ok", ok).put("t", tokens).put("l", latMs).put("e", err)
    companion object {
        fun from(j: JSONObject) = UsageEvent(
            j.optLong("ts"), j.optString("p"), j.optString("m"), j.optBoolean("ok"),
            j.optInt("t"), j.optLong("l"), j.optString("e"))
    }
}

/** Wishlist item 8 (v1.3.0): a per-client LAN-server access key. Every
 *  device or app that calls the phone's LAN API gets its own key, so one
 *  leaky client can be revoked without touching the rest. Stored with the
 *  same KeyVault encryption as provider keys; the key value itself is never
 *  logged. */
class ClientKey(val id: String, var name: String, var key: String,
                var created: Long, var enabled: Boolean = true) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("key", KeyVault.encrypt(key))
        .put("created", created)
        .put("enabled", enabled)
    companion object {
        fun from(j: JSONObject) = ClientKey(
            j.optString("id"),
            j.optString("name"),
            KeyVault.decrypt(j.optString("key", "")),
            j.optLong("created", 0L),
            j.optBoolean("enabled", true))
    }
}

/** Phase B: one MCP (Model Context Protocol) server the user added. The
 *  auth header value is encrypted like every other secret. */
class McpServer(val id: String, var name: String, var url: String,
                var enabled: Boolean = true,
                var headerName: String = "", var headerValue: String = "") {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("url", url)
        .put("enabled", enabled)
        .put("headerName", headerName)
        .put("headerValue", KeyVault.encrypt(headerValue))
    companion object {
        fun from(j: JSONObject) = McpServer(
            j.optString("id"),
            j.optString("name"),
            j.optString("url"),
            j.optBoolean("enabled", true),
            j.optString("headerName"),
            KeyVault.decrypt(j.optString("headerValue", "")))
    }
}


/** v1.4.2: one entry of the ONE favourite-model combo — a provider ID (never
 *  the name, which the user can edit) plus a model id. Stored as an ordered
 *  plain list in config.json so a future multi-combo change stays a UI
 *  change, not a data migration. */
class ComboEntry(val p: String, val m: String) {
    fun toJson(): JSONObject = JSONObject().put("p", p).put("m", m)
}

/** v1.4.3 wishlist 65: one named combo — a stable id (activeComboId points
 *  here), a user-editable name (wishlist 66: every combo renames, the
 *  migrated favourite included), and its ordered entries (wishlist 67: no
 *  length cap; duplicate pairs still refused). */
class Combo(val id: String, var name: String, val entries: MutableList<ComboEntry> = ArrayList()) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name)
        .put("entries", JSONArray().apply { for (e in entries) put(e.toJson()) })
    companion object {
        fun from(j: JSONObject): Combo {
            val entries = ArrayList<ComboEntry>()
            // P2-7 (recheck part 3): linear dedupe — entries.none{}
            // per entry made loading a large combo quadratic. The
            // combo itself stays uncapped (owner decision).
            val seenPairs = HashSet<String>()
            val a = j.optJSONArray("entries")
            if (a != null) for (i in 0 until a.length()) {
                try {
                    val o = a.getJSONObject(i)
                    val pid = o.optString("p"); val mid = o.optString("m")
                    if (pid.isNotBlank() && mid.isNotBlank() &&
                        seenPairs.add(pid + "\u0001" + mid))
                        entries.add(ComboEntry(pid, mid))
                } catch (e: Exception) {}
            }
            return Combo(j.optString("id"),
                j.optString("name", "Combo").ifBlank { "Combo" }, entries)
        }
    }
}

class Settings(var systemPrompt: String, var defaultProviderId: String, var defaultModel: String,
                var lastUsedModel: String = "",
                /** v0.8.0: auto-failover across providers on a retryable failure. */
                var autoFailover: Boolean = true,
                var onboarded: Boolean = false,
                /** v1.0.0: FreeLLMAPI-style appearance + LAN server options. */
                var theme: String = "dark",
                var serverPort: Int = 3001,
                var serverAutoStart: Boolean = false,
                var serverBatteryGuard: Boolean = true,
                var unifiedKey: String = "",
                var catalogSyncedAt: Long = 0,
                /** v1.2.1: the 🌐 web-search toggle is sticky — on stays on
                 *  until the user taps it off, across messages and restarts. */
                var searchOn: Boolean = false,
                /** v1.2.4 item 18: tool calling on/off (Settings > Tools). */
                var toolsOn: Boolean = false,
                /** v1.2.10 item 4: usage insight — a flat estimated price per
                 *  1M tokens (USD) the user sets on the Analytics screen; 0
                 *  = no cost estimate shown. Free relays make this an
                 *  estimate only, never a bill. */
                var estPricePerM: Double = 0.0,
                /** v1.3.0 wishlist item 1: which web-search provider runs first.
                 *  "auto" tries every provider that has its credential, then
                 *  DuckDuckGo; a fixed choice keeps DuckDuckGo as fallback. */
                var searchProvider: String = "auto",
                /** Brave Search API subscription token (api.search.brave.com). */
                var searchBraveKey: String = "",
                /** Tavily API key (api.tavily.com). */
                var searchTavilyKey: String = "",
                /** Serper.dev API key (google.serper.dev). */
                var searchSerperKey: String = "",
                /** Exa API key (api.exa.ai). */
                var searchExaKey: String = "",
                /** Freshness filter: "" (any), "day", "week", "month" or "year". */
                var searchDateFilter: String = "",
                /** Wishlist item 36: each API can be switched off with a
                 *  tickbox without deleting its key. */
                var searchBraveOn: Boolean = true,
                var searchTavilyOn: Boolean = true,
                var searchSerperOn: Boolean = true,
                var searchExaOn: Boolean = true,
                /** v1.3.4: opt-in parallel race. Off = credit saver, one
                 *  provider at a time, first success stops the chain. */
                var searchParallelRace: Boolean = false,
                /** v1.3.0 wishlist item 7: image compression before send —
                 *  "original", "high", "balanced" (default, the old behaviour)
                 *  or "small". */
                    var imageQuality: String = "balanced",
                /** Wishlist item 34: auto context compression fires when the
                 *  chat history crosses this many characters (~80% of an
                 *  assumed 8k-token window); 0 = compression off. */
                var compBudgetChars: Int = CompKit.DEFAULT_BUDGET) {
    /** v1.3.7 item 42: visual style — "classic" (ChatGPT-like neutral) or
     *  "material" (Material You tonal surfaces, bigger radii). */
    var themeStyle: String = "classic"
    /** v1.3.12 modern-UI item 1: wallpaper-derived accent is opt-in
     *  (default OFF) — the brand emerald stays the default in both themes. */
    var dynamicColor: Boolean = false
    /** v1.3.7 item 39: models a provider permanently refused (404 "does not
     *  exist" / "answers only ..."). The router skips them until the user
     *  refreshes that provider's model list. P1-4: keyed by provider ID
     *  (the legacy name keying migrates onto ids at load). */
    var deadModels: LinkedHashMap<String, MutableSet<String>> = LinkedHashMap()
    /** Item 13: deep research — explicit opt-in; runs every enabled provider
     *  and asks the model to cite its sources. Uses more quota per search. */
    var searchDeep: Boolean = false
    /** DeepThink: when on, a reasoning model's thinking streams live in a
     *  collapsible card. One global toggle (composer button + the Settings
     *  row share it); models that send no reasoning are untouched. */
    var deepThinkOn: Boolean = false
    /** Item 12: reusable prompt templates — tapping one inserts it into the
     *  input box; it never auto-sends. Editable in the picker. */
    var promptTemplates: MutableList<String> = mutableListOf(
        "Summarize this in simple words:\n\n",
        "Translate to Bangla:\n\n",
        "Explain step by step:\n\n",
        "Find the bug in this code and fix it:\n\n",
        "Proofread and improve this text:\n\n")
    /** Wishlist item 8: HTTPS on the LAN server (self-signed cert). */
    var serverTls: Boolean = false
    /** Wishlist item 8: per-client LAN-server keys; the unified key stays
     *  valid too, so nothing breaks on upgrade. */
    var clientKeys: MutableList<ClientKey> = ArrayList()
    /** Phase B: MCP servers (Streamable HTTP) the tool loop can call. */
    var mcpServers: MutableList<McpServer> = ArrayList()

    /** v1.4.3 wishlist 65: named combos — one ordered chain each. The model
     *  picker's combo row uses the active one (no Auto escape). Old configs
     *  migrate the single favouriteCombo into a combo named "Favourite
     *  combo"; entries carry no length cap (wishlist 67). */
    var combos: MutableList<Combo> = ArrayList()
    /** v1.4.3 wishlist 66: which combo the picker's combo row routes
     *  through; blank = the first combo. */
    var activeComboId: String = ""
    /** v1.4.3 wishlist 63: global Test-all results, keyed "providerId|model".
     *  One result per model no matter which combo tested it, so the same
     *  model is never retested per combo. Old configs load empty. */
    var comboResults: LinkedHashMap<String, Router.ComboResult> = LinkedHashMap()
    var comboResultDetails: MutableMap<String, String> = HashMap()
    /** P0-9: one lock for the shared Test-all result maps — the UI thread
     *  writes them (worker results posted), the flush thread serialises them
     *  from copies. */
    val comboLock = Any()
    /** v1.4.3: the last Test-all summary line and when it ran. */
    var comboTestSummary: String = ""
    var comboTestAt: Long = 0
    fun toJson(): JSONObject = JSONObject()
        .put("systemPrompt", systemPrompt)
        .put("defaultProviderId", defaultProviderId)
        .put("defaultModel", defaultModel)
        .put("lastUsedModel", lastUsedModel)
        .put("autoFailover", autoFailover)
        .put("onboarded", onboarded)
        .put("theme", theme)
        .put("serverPort", serverPort)
        .put("serverAutoStart", serverAutoStart)
        .put("serverBatteryGuard", serverBatteryGuard)
        .put("unifiedKey", KeyVault.encrypt(unifiedKey))
        .put("catalogSyncedAt", catalogSyncedAt)
        .put("searchOn", searchOn)
        .put("toolsOn", toolsOn)
        .put("estPricePerM", estPricePerM)
        .put("searchProvider", searchProvider)
        .put("searchBraveKey", KeyVault.encrypt(searchBraveKey))
        .put("searchTavilyKey", KeyVault.encrypt(searchTavilyKey))
        .put("searchSerperKey", KeyVault.encrypt(searchSerperKey))
        .put("searchExaKey", KeyVault.encrypt(searchExaKey))
        .put("searchDateFilter", searchDateFilter)
        .put("searchBraveOn", searchBraveOn)
        .put("searchTavilyOn", searchTavilyOn)
        .put("searchSerperOn", searchSerperOn)
        .put("searchExaOn", searchExaOn)
        .put("searchParallelRace", searchParallelRace)
        .put("searchDeep", searchDeep)
        .put("promptTemplates", JSONArray().apply { for (t in promptTemplates) put(t) })
        .put("imageQuality", imageQuality)
        .put("compBudgetChars", compBudgetChars)
        .put("deepThinkOn", deepThinkOn)
        .put("themeStyle", themeStyle)
        .put("dynamicColor", dynamicColor)
        .put("deadModels", JSONObject().apply {
            // P2-6 (recheck part 3): copy under the same lock markDead
            // writes under — the flush thread iterated the live map
            // unlocked and could CME/tear a config snapshot.
            val dmCopy = synchronized(deadModels) {
                deadModels.mapValues { ArrayList(it.value) }
            }
            for ((k, v) in dmCopy) put(k, JSONArray().apply { for (m in v) put(m) })
        })
        .put("serverTls", serverTls)
        .put("clientKeys", JSONArray().apply {
            for (k in clientKeys) put(k.toJson())
        })
        .put("mcpServers", JSONArray().apply {
            for (m in mcpServers) put(m.toJson())
        })
        .put("activeComboId", synchronized(comboLock) { activeComboId })
        .put("combos", JSONArray().apply {
            // A33 r2: copy under comboLock — the flush thread walked the
            // live list/entries while the editor mutated them.
            val cs = synchronized(comboLock) {
                combos.map { Combo(it.id, it.name, ArrayList(it.entries)) }
            }
            for (c in cs) put(c.toJson())
        })
        .put("comboResults", JSONObject().apply {
            // P0-9: serialise copies under comboLock — the flush thread must
            // never walk the live maps while the UI thread mutates them.
            val resCopy: Map<String, Router.ComboResult> =
                synchronized(comboLock) { LinkedHashMap(comboResults) }
            val detCopy: Map<String, String> =
                synchronized(comboLock) { HashMap(comboResultDetails) }
            for ((k, r) in resCopy)
                put(k, JSONObject().put("ok", r.ok).put("rl", r.rateLimited).put("ms", r.ms))
        })
        .put("comboResultDetails", JSONObject().apply {
            val detCopy: Map<String, String> =
                synchronized(comboLock) { HashMap(comboResultDetails) }
            // P2-10 (recheck part 3): test details persist — redact
            // on the way out (an upstream body can echo the API key).
            for ((k, v) in detCopy) put(k, TraceLog.redact(v))
        })
        .put("comboTestSummary", comboTestSummary)
        .put("comboTestAt", comboTestAt)

    companion object {
        /** Wishlist item 7: the compression choice maps to (maxDim, jpeg
         *  quality); null = original, keep the picked file's bytes untouched.
         *  Pure data here (not in Attachments) so JVM tests can check the
         *  mapping without touching android.util classes. */
        fun imageQualityParams(setting: String): Pair<Int, Int>? = when (setting) {
            "original" -> null
            "high" -> 2048 to 90
            "small" -> 1024 to 70
            else -> 1568 to 85 // "balanced" and anything unknown
        }

        fun from(j: JSONObject) = Settings(j.optString("systemPrompt", "You are a helpful assistant."),
            j.optString("defaultProviderId"), j.optString("defaultModel"),
            j.optString("lastUsedModel", ""),
            j.optBoolean("autoFailover", true),
            j.optBoolean("onboarded", false),
            j.optString("theme", "dark"),
            j.optInt("serverPort", 3001),
            j.optBoolean("serverAutoStart", false),
            j.optBoolean("serverBatteryGuard", true),
            KeyVault.decrypt(j.optString("unifiedKey", "")),
            j.optLong("catalogSyncedAt", 0),
            j.optBoolean("searchOn", false),
            j.optBoolean("toolsOn", false),
            j.optDouble("estPricePerM", 0.0),
            j.optString("searchProvider", "auto"),
            KeyVault.decrypt(j.optString("searchBraveKey", "")),
            KeyVault.decrypt(j.optString("searchTavilyKey", "")),
            KeyVault.decrypt(j.optString("searchSerperKey", "")),
            KeyVault.decrypt(j.optString("searchExaKey", "")),
            j.optString("searchDateFilter", ""),
            j.optBoolean("searchBraveOn", true),
            j.optBoolean("searchTavilyOn", true),
            j.optBoolean("searchSerperOn", true),
            j.optBoolean("searchExaOn", true),
            j.optBoolean("searchParallelRace", false),
            j.optString("imageQuality", "balanced")).apply {
            // Wishlist item 34: old config.json files have no budget — default.
            compBudgetChars = j.optInt("compBudgetChars", CompKit.DEFAULT_BUDGET)
            // DeepThink: old configs default to off.
            deepThinkOn = j.optBoolean("deepThinkOn", false)
            // v1.3.7 items 39/42: dead-model registry + the style choice.
            themeStyle = j.optString("themeStyle", "classic")
            dynamicColor = j.optBoolean("dynamicColor", false)
            deadModels = LinkedHashMap()
            val dmj = j.optJSONObject("deadModels")
            if (dmj != null) {
                val kit = dmj.keys()
                while (kit.hasNext()) {
                    val k = kit.next()
                    try {
                        val set = LinkedHashSet<String>()
                        val arr = dmj.optJSONArray(k) ?: JSONArray()
                        for (i in 0 until arr.length()) set.add(arr.optString(i))
                        if (set.isNotEmpty()) deadModels[k] = set
                    } catch (e: Exception) {}
                }
            }
            // Item 13: deep research is opt-in; old configs default to off.
            searchDeep = j.optBoolean("searchDeep", false)
            // Item 12: absent templates keep the built-in defaults.
            val ta = j.optJSONArray("promptTemplates")
            if (ta != null) {
                promptTemplates = ArrayList()
                for (i in 0 until ta.length()) promptTemplates.add(ta.optString(i))
            }
            serverTls = j.optBoolean("serverTls", false)
            clientKeys = ArrayList()
            val ka = j.optJSONArray("clientKeys")
            if (ka != null) for (i in 0 until ka.length()) {
                try { clientKeys.add(ClientKey.from(ka.getJSONObject(i))) } catch (e: Exception) {}
            }
            // Phase B: MCP servers; a corrupt entry is skipped, not fatal.
            mcpServers = ArrayList()
            val msa = j.optJSONArray("mcpServers")
            if (msa != null) for (i in 0 until msa.length()) {
                try {
                    val ms = McpServer.from(msa.getJSONObject(i))
                    if (ms.id.isNotBlank() && ms.url.isNotBlank() &&
                        mcpServers.none { it.id == ms.id }) mcpServers.add(ms)
                } catch (e: Exception) {}
            }

            // v1.4.3 wishlist 65: named combos. Old configs without the
            // "combos" key migrate the single favouriteCombo into one combo
            // named "Favourite combo" (wishlist 66: it renames like the rest).
            combos = ArrayList()
            val ca2 = j.optJSONArray("combos")
            if (ca2 != null) for (i in 0 until ca2.length()) {
                try {
                    val c = Combo.from(ca2.getJSONObject(i))
                    if (c.id.isNotBlank() && combos.none { it.id == c.id }) combos.add(c)
                } catch (e: Exception) {}
            }
            if (combos.isEmpty()) {
                val legacy = ArrayList<ComboEntry>()
                val ca = j.optJSONArray("favouriteCombo")
                if (ca != null) for (i in 0 until ca.length()) {
                    try {
                        val o = ca.getJSONObject(i)
                        val pid = o.optString("p")
                        val mid = o.optString("m")
                        if (pid.isNotBlank() && mid.isNotBlank() &&
                            legacy.none { it.p == pid && it.m == mid })
                            legacy.add(ComboEntry(pid, mid))
                    } catch (e: Exception) {}
                }
                if (legacy.isNotEmpty())
                    combos.add(Combo("favourite", "Favourite combo", legacy))
            }
            activeComboId = j.optString("activeComboId", "")
            if (activeComboId.isNotBlank() && combos.none { it.id == activeComboId })
                activeComboId = ""
            // v1.4.3 wishlist 63: Test-all results survive restarts.
            comboResults = LinkedHashMap()
            val crj = j.optJSONObject("comboResults")
            if (crj != null) {
                val kit = crj.keys()
                while (kit.hasNext()) {
                    val k = kit.next()
                    try {
                        val o = crj.getJSONObject(k)
                        comboResults[k] = Router.ComboResult(
                            o.optBoolean("ok"), o.optBoolean("rl"), o.optLong("ms"))
                    } catch (e: Exception) {}
                }
            }
            comboResultDetails = HashMap()
            val cdj = j.optJSONObject("comboResultDetails")
            if (cdj != null) {
                val kit2 = cdj.keys()
                while (kit2.hasNext()) {
                    val k2 = kit2.next()
                    try { comboResultDetails[k2] = TraceLog.redact(cdj.optString(k2)) } catch (e: Exception) {}
                }
            }
            comboTestSummary = j.optString("comboTestSummary", "")
            comboTestAt = j.optLong("comboTestAt", 0)
        }
    }
}

/** Recheck R2-C P1-8: process death mid-stream. The streaming placeholder
 *  (and any live search/tool note) is created partial=true and only
 *  cleared when the stream finishes, so a save landing mid-stream (the
 *  onPause flush) persists it MARKED instead of as an ordinary completed
 *  reply. On load this converts that tail: live notes are relabelled
 *  interrupted, and an error row (never persisted itself, so it is
 *  regenerated on each load until the user acts) offers Retry below the
 *  fragment. Queued flags on user turns up to the fragment clear — that
 *  turn WAS sent, so flushOutbox must not append a second reply under
 *  the fragment; queued turns after it keep their flag. Nothing is ever
 *  deleted here: a partial fragment / thinking-only row stays as data.
 *  A partial row that is not at the tail (the user already moved on in
 *  an earlier session) is left exactly as it was. Returns true when an
 *  interrupted tail was converted. Pure: the JVM suite pins the shapes. */
fun markInterruptedTail(msgs: MutableList<Msg>, now: Long): Boolean {
    var converted = false
    for (m in msgs) if (m.role == "note" && (m.partial ||
            // Recheck P2-6 (Dec 16): a pre-partial-marking build could
            // persist the transient searching note verbatim (process
            // death mid-search) — it loaded as a permanent "Searching
            // the web…" row. The exact transient text can only be that
            // leftover (a finished search rewrites the note), so it
            // relabels interrupted like a partial live note. The
            // tail logic below still adds no error row when a completed
            // reply already follows it.
            m.content == "🔍 Searching the web…")) {
        m.partial = false
        if (!m.content.endsWith("interrupted"))
            m.content = m.content.removeSuffix("…") + " — interrupted"
        converted = true
    }
    // The interrupted reply is the tail assistant row, allowing note rows
    // above/below it (search/tool notes sit above the placeholder).
    var i = msgs.size - 1
    while (i >= 0 && msgs[i].role == "note") i--
    val tailPartial = i >= 0 && msgs[i].role == "assistant" && msgs[i].partial
    if (!tailPartial && !converted) return false
    if (!tailPartial) {
        // Only live notes were interrupted (the placeholder was still
        // blank and never persisted): the turn still needs its Retry,
        // but only when no completed reply already follows the notes.
        var j = msgs.size - 1
        while (j >= 0 && msgs[j].role == "note") j--
        if (j >= 0 && msgs[j].role == "assistant") return true
        i = j
    }
    for (k in 0..i) if (msgs[k].role == "user") msgs[k].queued = false
    if ((i + 1 until msgs.size).none { msgs[it].role == "error" })
        msgs.add(Msg("error", "Reply interrupted — tap Retry to resend.", now))
    return true
}

/** v1.3.11 item 49: a retry must clear the tail it is about to replace —
 *  trailing error rows first, then a trailing assistant message that is
 *  blank or an interrupted partial fragment (partial=true). A complete
 *  assistant reply stays. Returns true when anything was removed. */
fun trimForRetryTail(msgs: MutableList<Msg>): Boolean {
    var removed = false
    // P2: the old order (errors, then notes, then one assistant) stopped at
    // the first role change, so an [error, note, error] tail left the first
    // error alive. One loop walks the whole tail in any mix.
    while (msgs.isNotEmpty()) {
        val last = msgs.last()
        when {
            last.role == "error" || last.role == "note" -> {
                msgs.removeAt(msgs.size - 1); removed = true
            }
            last.role == "assistant" && (last.content.isBlank() || last.partial) -> {
                msgs.removeAt(msgs.size - 1); removed = true
            }
            else -> return removed
        }
    }
    return removed
}

/** v1.3.19 item 63: identity of the palette Ui.applyTheme would build from
 *  these inputs. Equal keys mean "nothing changed" — the caller no-ops
 *  instead of bumping the theme epoch and invalidating every render cache.
 *  Pure so the test suite can pin each field's effect. */
fun themeKey(mode: String, dark: Boolean, dynamicColor: Boolean, themeStyle: String): String =
    mode + "|" + dark + "|" + dynamicColor + "|" + themeStyle

/** v1.5.2 P1 (owner bug report): pick a readable text colour for a bubble
 *  background. WCAG-style relative luminance; light backgrounds get dark ink,
 *  dark ones get white. Pure so the JVM suite can pin the choice. */
fun readableTextOn(bg: Int): Int {
    fun lin(c: Int): Double {
        val s = (c and 0xFF) / 255.0
        return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
    }
    val l = 0.2126 * lin(bg shr 16) + 0.7152 * lin(bg shr 8) + 0.0722 * lin(bg)
    return if (l > 0.45) 0xFF10231C.toInt() else 0xFFFFFFFF.toInt()
}
