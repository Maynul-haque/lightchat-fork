package bd.desertfox.lightchat

import java.util.concurrent.ConcurrentHashMap

/** v0.9.0: free-tier auto-routing engine, modelled on the decoded FreeLLMAPI
 *  router: an ordered chain of candidates, cooldowns for busy/limited/auth
 *  entries, an optional daily request quota per provider, and two ordering
 *  strategies — fixed priority, or Thompson sampling over each provider's
 *  success record so good providers float up and untried ones get explored.
 *  Cooldown state lives in memory for the current process; the maps are
 *  concurrent because two chats (and the LAN server) can route at once. */
object Router {
    class Candidate(val p: Provider, val model: String)

    internal val modelCool = ConcurrentHashMap<String, Long>()    // "pid|model" -> until ms
    private val providerCool = ConcurrentHashMap<String, Long>() // "pid" -> until ms (bad key / bot wall)
    // v1.2.0: multi-key rotation — every provider may hold several keys on the
    // same base URL; quota stacks across them. keyCursor is the next key slot
    // to try; keyCool parks one key without touching the others.
    private val keyCursor = ConcurrentHashMap<String, Int>()
    private val keyCool = ConcurrentHashMap<String, Long>()
    // Muse residual A27 (Dec 15): an AUTH-parked key is remembered so a
    // blanket clearCool cannot un-park it — the user must fix that key.
    private val keyAuthPark = ConcurrentHashMap<String, Long>()
    // R2-A P1-1 (Dec 16): key parks identify the key by VALUE, not by
    // slot index. Candidates are deep-copy snapshots; an in-flight attempt
    // that fails (or succeeds) after the user replaced/reordered/deleted
    // keys mid-flight used to park/credit whatever key NOW sat in the old
    // slot. The park key is length-prefixed provider id + key value, so
    // a park follows its own credential across slots and can never land
    // on a different key. parkLock serialises park mutations against
    // onKeysEdited/forgetProvider so a concurrent cool() for a key that
    // stays in the list is never lost in a collect/remove/reinsert.
    // Nothing external is called while parkLock is held (lock order:
    // Store.providers -> parkLock on the import path).
    private val parkLock = Any()
    // Providers deleted via forgetProvider: an in-flight failure landing
    // after the delete must not recreate parks for the deleted id (a
    // restored row reusing the id would inherit them). Cleared when a
    // live row with the id is seen again (pickKey/cool). forgetGen is a
    // monotonic per-id counter so a delete DURING cool()/noteUse() is
    // detected even if a restore raced in between.
    private val forgottenProviders = ConcurrentHashMap.newKeySet<String>()
    private val forgetGen = ConcurrentHashMap<String, Long>()

    private fun parkKey(providerId: String, keyValue: String): String =
        providerId.length.toString() + ":" + providerId + "|" + keyValue

    private fun parkPrefix(providerId: String): String =
        providerId.length.toString() + ":" + providerId + "|"

    /** v1.2.0: model-id sentinel for "Auto — the routing strategy picks". */
    const val AUTO = "__auto__"

    /** v1.4.2: model-id sentinel for "Favourite combo" — the chat's model
     *  field holds this exactly like Auto, and it must never be displayed
     *  raw or sent to a provider (Router.displayModel maps it for UI/export). */
    const val COMBO = "__combo__"

    /** Muse residual A22 r2 (Dec 15): structural model-failure mark.
     *  ChatClient prefixes failures IT identified as model-level (a
     *  200-with-error payload, a refusal field, malformed tool arguments,
     *  an invalid/empty/truncated reply) with this mark before onError;
     *  retryable() fails over on the mark alone instead of keyword-guessing
     *  an arbitrary provider payload. streamAuto strips the mark before
     *  anything user-visible (error text, logs, parking). */
    const val MODEL_FAIL_MARK = "\u0001model-fail\u0001"

    private const val LIMIT_COOL_MS = 90_000L          // 429 / busy / overload
    private const val DAY_COOL_MS = 15 * 60_000L       // daily quota or credits exhausted
    private const val AUTH_COOL_MS = 24 * 60 * 60_000L // 401/403 — key is not valid

    /** UTC day key; daily quotas reset when this changes. */
    fun todayUTC(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date())

    fun resetDay() {
        val today = todayUTC()
        // P1-33: the reset WRITES, so it walks the live list under the store
        // lock — a deep snapshot would drop the writes. The read-only walks
        // below take deep snapshots instead.
        synchronized(Store.providers) {
            for (p in Store.providers) if (p.dailyDay != today) {
                // C2 r4 (owner residue, Dec 16): the counter writes take
                // the provider monitor edit{}/deepCopy() use — under
                // Store.providers alone they could tear against an
                // editor shrink of the parallel key lists.
                synchronized(p) {
                    p.dailyDay = today
                    p.dailyUsed = 0
                    // v1.2.0: per-key counters reset with the day too.
                    for (i in p.keyDay.indices) p.keyDay[i] = today
                    for (i in p.keyUsed.indices) p.keyUsed[i] = 0
                }
            }
        }
    }

    /** v1.2.0: per-key quota — key i still has room under the daily limit. */
    fun keyQuotaLeft(p: Provider, idx: Int): Boolean {
        if (p.dailyLimit <= 0) return true
        return (p.keyUsed.getOrNull(idx) ?: 0) < p.dailyLimit
    }

    /** True when at least one key still has quota — per-key limits stack. */
    private fun anyQuota(p: Provider): Boolean {
        if (p.dailyLimit <= 0) return true
        for (i in p.keys.indices) if (keyQuotaLeft(p, i)) return true
        return false
    }

    /** The auto chain: the conversation's pair first, then every other
     *  visible model ordered by the ONE auto strategy — Test-all results
     *  (v1.4.3 wishlist 64): Ready fastest first, 429-Ready next, untested
     *  in catalog order, Failed last. Capped, like the old chain. */
    fun candidates(primaryIn: Provider, model: String, auto: Boolean): List<Candidate> {
        sweep()
        resetDay()
        // A33 r2: the caller-supplied primary was the LIVE provider — its
        // models/allowed/keys were iterated unsynchronised while the editor
        // could mutate them. Route on a deep-copy snapshot like every other
        // candidate (noteUse/keyCursor write through to the live row by id).
        val primary = primaryIn.deepCopy()
        val out = ArrayList<Candidate>()
        out.add(Candidate(primary, model))
        if (!auto) return out
        // P2-7 (recheck part 3): stream the catalog into two bounded
        // top-K heaps (healthy, cooled) instead of materialising and
        // fully ranking the whole rest-of-catalog for a 12-slot chain.
        // Rank key = comboRank's order: bucket, probe ms (Ready only),
        // original position. The combo itself is NOT capped (owner
        // decision); this is only the Auto chain's existing 12 cap.
        val res = synchronized(Store.settings.comboLock) {
            HashMap(Store.settings.comboResults)
        }
        val slots = 12 - out.size
        class Scored(val c: Candidate, val bucket: Int, val ms: Long, val idx: Int)
        val rankCmp = compareBy<Scored>({ it.bucket }, { it.ms }, { it.idx })
        // Worst-at-head heaps, capped at the slots they can ever fill.
        val healthy = java.util.PriorityQueue<Scored>(rankCmp.reversed())
        val cooled = java.util.PriorityQueue<Scored>(rankCmp.reversed())
        var seq = 0
        fun offer(c: Candidate) {
            val r = res[c.p.id + "|" + c.model]
            val bucket = when {
                r == null -> 2
                r.ok && !r.rateLimited -> 0
                r.ok -> 1
                else -> 3
            }
            val s = Scored(c, bucket, if (bucket == 0) r!!.ms else 0L, seq++)
            val heap = if (isCool(c)) cooled else healthy
            if (heap.size < slots) heap.add(s)
            else if (slots > 0 && rankCmp.compare(s, heap.peek()) < 0) {
                heap.poll(); heap.add(s)
            }
        }
        // P2-1: a provider model list that repeats a model id produced
        // duplicate chain candidates; dedupe by (provider, model), keeping
        // the first occurrence's position.
        val seen = HashSet<String>()
        // P2-B: the primary's sibling walk ignored the provider's enabled
        // flag and key state — a disabled or keyless primary still added its
        // other models to the chain (they could only fail with 401/403).
        if (primary.enabled && primary.validKeys().isNotEmpty() && anyQuota(primary)) {
            for (m in primary.models) {
                if (m == model) continue
                // v1.4.0 routing (finding: the primary loop ignored Allowed):
                // the failover walk over the primary's own models honours
                // the Allowed set like every other provider's loop does.
                if (primary.allowed.isNotEmpty() && m !in primary.allowed) continue
                if (isDead(Candidate(primary, m))) continue
                if (seen.add(primary.id + "|" + m)) offer(Candidate(primary, m))
            }
        }
        // P1-33: an iteration-safe snapshot — the UI adds/deletes providers
        // while chat + LAN threads walk the same list (CME).
        val pool = Store.providersSnapshot(true).filter {
            it.enabled && it.id != primary.id && it.validKeys().isNotEmpty() &&
                it.models.isNotEmpty() && anyQuota(it)
        }
        for (p in pool) {
            for (m in p.models) {
                if (p.allowed.isNotEmpty() && m !in p.allowed) continue
                if (isDead(Candidate(p, m))) continue
                if (seen.add(p.id + "|" + m)) offer(Candidate(p, m))
            }
        }
        for (s in healthy.sortedWith(rankCmp) + cooled.sortedWith(rankCmp)) {
            if (out.size >= 12) break
            out.add(s.c)
        }
        return out
    }

    /** v1.4.3 wishlist 65: the ACTIVE combo's chain — its entries in the
     *  user's hand-picked order. No strategy reordering (the user hand-
     *  ordered this list). An entry is skipped when its provider was
     *  deleted, is disabled, has no valid keys, has no quota, or the model
     *  is dead; cooled entries stay. Allowed does NOT apply inside a combo
     *  — the user hand-picked these models. */
    fun comboCandidates(): List<Candidate> {
        sweep()
        resetDay()
        val combo = activeCombo() ?: return emptyList()
        val out = ArrayList<Candidate>()
        val seen = HashSet<String>()  // P2-B: one pair listed twice in a combo
        // produced two chain entries for the same model (double spend).
        // P2-3 (recheck part 3): ONE deep snapshot for the whole walk —
        // the per-entry snapshot deep-copied every provider once per
        // combo entry (quadratic with uncapped combos).
        val byId = Store.providersSnapshot(true).associateBy { it.id }
        for (e in combo.entries) {
            val p = byId[e.p] ?: continue
            if (!p.enabled) continue
            if (p.validKeys().isEmpty()) continue
            if (!anyQuota(p)) continue
            if (isDead(Candidate(p, e.m))) continue
            if (!seen.add(p.id + "|" + e.m)) continue
            // P2-B revision: NO length cap here — v1.4.3 item 67 removed the
            // combo length cap on purpose (TestMain30 pins a 15-entry combo
            // walking whole); only the duplicate-pair dedupe stays.
            out.add(Candidate(p, e.m))
        }
        return out
    }

    /** v1.4.3 wishlist 67: add one entry to a combo — no duplicate
     *  (provider, model) pair, no length cap. Returns false when the entry
     *  is a duplicate or blank; the caller toasts. Pure, so the editor and
     *  the JVM tests share one rule. */
    fun comboAdd(list: MutableList<ComboEntry>, p: String, m: String): Boolean {
        if (p.isBlank() || m.isBlank()) return false
        if (list.any { it.p == p && it.m == m }) return false
        list.add(ComboEntry(p, m))
        return true
    }

    /** v1.4.5: the editor's drag-and-drop drop target — move the entry at
     *  [from] so it lands at [to], adjusting for the removal shift (when
     *  moving down, the destination shrinks by one after the removal). Pure,
     *  so the editor row and the JVM tests share one rule. */
    fun comboMove(list: MutableList<ComboEntry>, from: Int, to: Int): Boolean {
        if (from < 0 || from >= list.size || to < 0 || to >= list.size || from == to) return false
        val moved = list.removeAt(from)
        // The moved entry takes the drop target's slot and everything
        // between shifts by one, whichever direction the drag went.
        list.add(to, moved)
        return true
    }

    /** v1.4.2: one Test-all result in the combo selector. rateLimited marks
     *  the 429-still-works probe answer; ms is the measured probe time. */
    class ComboResult(val ok: Boolean, val rateLimited: Boolean, val ms: Long)

    /** v1.4.2: the combo selector's display ranking, pure so the JVM tests
     *  pin it. Entries are (key, result-or-null, original index). Order:
     *  (1) Ready models, fastest probe time first; (2) 429-Ready — a fast
     *  rate limit must never outrank a model that actually answered;
     *  (3) untested models in their original order; (4) Failed models. */
    fun comboRank(entries: List<Triple<String, ComboResult?, Int>>): List<String> {
        fun bucket(r: ComboResult?): Int = when {
            r == null -> 2
            r.ok && !r.rateLimited -> 0
            r.ok -> 1
            else -> 3
        }
        return entries.sortedWith(compareBy(
            { bucket(it.second) },
            { r -> if (bucket(r.second) == 0) r.second!!.ms else 0L },
            { it.third }
        )).map { it.first }
    }

    /** v1.4.3 wishlist 62: a provider's visible models — its Allowed set,
     *  when non-empty, keeps only those ids (catalog order); an empty set
     *  shows the whole catalog. Pure, so the combo picker and the JVM tests
     *  share one rule. */
    fun comboVisibleModels(models: List<String>, allowed: Set<String>): List<String> =
        if (allowed.isEmpty()) models else models.filter { allowed.contains(it) }

    /** Muse residual (item 69): a provider sits in the auto chain only when
     *  it is enabled AND its Allowed set leaves at least one visible model —
     *  the chain builder filters every candidate through p.allowed, so an
     *  enabled provider with everything Allowed-filtered out contributes
     *  nothing and its row must not read as live. Pure, so the row and the
     *  JVM tests share one rule. */
    fun providerInChain(enabled: Boolean, models: List<String>, allowed: Set<String>): Boolean =
        enabled && comboVisibleModels(models, allowed).isNotEmpty()

    /** Muse residual B69 (round 3): per-model liveness — a single model is
     *  in the chain only when its provider is enabled AND the Allowed set
     *  does not hide it. Same rule as providerInChain, one model at a time,
     *  so the models screen's per-model rows and the JVM tests share it. */
    fun modelInChain(enabled: Boolean, model: String, allowed: Set<String>): Boolean =
        enabled && comboVisibleModels(listOf(model), allowed).isNotEmpty()

    /** v1.4.3: the "providerId|model" keys a Test-all run can still address —
     *  the given providers' visible models (Allowed-filtered). Stale result
     *  entries are pruned to this set when a run finishes. Pure. */
    fun comboLiveKeys(providers: List<Triple<String, List<String>, Set<String>>>): Set<String> {
        val out = HashSet<String>()
        for ((pid, models, allowed) in providers)
            for (m in comboVisibleModels(models, allowed)) out.add(pid + "|" + m)
        return out
    }

    /** v1.4.3 wishlist 66: the combo the picker's combo row routes through —
     *  the one activeComboId names, else the first combo, else null. */
    fun activeCombo(): Combo? {
        // P1-33 r2: walk a snapshot copy. A33 r2: the copy is taken under
        // comboLock (the lock every combo writer now holds) and the returned
        // Combo is a deep copy — comboCandidates iterating live entries
        // raced the editor's add/remove/reorder (CME / torn chain).
        return synchronized(Store.settings.comboLock) {
            val combos = ArrayList(Store.settings.combos)
            val hit = combos.firstOrNull { it.id == Store.settings.activeComboId }
                ?: combos.firstOrNull()
            hit?.let { Combo(it.id, it.name, ArrayList(it.entries)) }
        }
    }

    /** v1.4.2: a short cooldown for the combo's slow first-response timeout —
     *  the model answered slowly, it is not busy or broken, so it gets a
     *  brief park instead of the 90 s busy cooldown. */
    fun coolSlow(c: Candidate, ms: Long) {
        modelCool[c.p.id + "|" + c.model] = System.currentTimeMillis() + ms
    }

    /** v1.4.2: the display name for a conversation's model field — sentinels
     *  never reach the UI or an export raw. v1.4.3: COMBO shows the active
     *  combo's own name (wishlist 66: it renames too). */
    fun displayModel(id: String): String = when (id) {
        COMBO -> activeCombo()?.name ?: "Favourite combo"
        AUTO -> "Auto"
        else -> id
    }

    /** v1.4.0 routing: in Auto mode the strategy picks the opener too, not
     *  just the fallback chain. v1.4.3 wishlist 64: the ONE strategy — the
     *  best Test-all result across every visible model opens (Ready fastest
     *  first, 429-Ready next, untested in catalog order, Failed last); with
     *  no results yet the catalog order (the conversation's provider first)
     *  still opens. Returns (provider, model), or null when nothing is
     *  routable. */
    fun pickAuto(primaryIn: Provider): Pair<Provider, String>? {
        sweep()
        resetDay()
        // A33 r2: snapshot the caller-supplied primary like candidates()
        // does — the live row's models/allowed were iterated unlocked.
        val primary = primaryIn.deepCopy()
        // P1-1: the primary is eligible on the same terms as every other
        // provider — a disabled, keyless or quota-exhausted primary can no
        // longer open an Auto chat while other providers stay filtered.
        val primaryOk = primary.enabled && primary.validKeys().isNotEmpty() &&
            primary.models.isNotEmpty() && anyQuota(primary)
        val others = Store.providersSnapshot(true).filter {
            it.enabled && it.id != primary.id && it.validKeys().isNotEmpty() &&
                it.models.isNotEmpty() && anyQuota(it)
        }
        val pool = if (primaryOk) listOf(primary) + others else others
        // P2-7 (recheck part 3): stream for the single best pair —
        // the old walk materialised every visible pair and sorted it
        // to read element 0. Rank key = comboRank's order; cooled
        // entries stay last-resort (P1-1), tracked separately.
        val res = synchronized(Store.settings.comboLock) {
            HashMap(Store.settings.comboResults)
        }
        var seq = 0
        var bestHealthy: Triple<Int, Long, Int>? = null
        var bestCooled: Triple<Int, Long, Int>? = null
        var pickHealthy: Pair<Provider, String>? = null
        var pickCooled: Pair<Provider, String>? = null
        fun better(a: Triple<Int, Long, Int>, b: Triple<Int, Long, Int>?): Boolean =
            b == null || a.first < b.first ||
                (a.first == b.first && (a.second < b.second ||
                    (a.second == b.second && a.third < b.third)))
        val seen = HashSet<String>()  // P2-1: duplicate model ids dedupe here
        for (p in pool) {
            for (m in p.models) {
                if (m.isBlank()) continue
                if (p.allowed.isNotEmpty() && m !in p.allowed) continue
                if (isDead(Candidate(p, m))) continue
                if (!seen.add(p.id + "|" + m)) continue
                val r = res[p.id + "|" + m]
                val bucket = when {
                    r == null -> 2
                    r.ok && !r.rateLimited -> 0
                    r.ok -> 1
                    else -> 3
                }
                val key = Triple(bucket, if (bucket == 0) r!!.ms else 0L, seq++)
                if (isCool(Candidate(p, m))) {
                    if (better(key, bestCooled)) { bestCooled = key; pickCooled = p to m }
                } else if (better(key, bestHealthy)) {
                    bestHealthy = key; pickHealthy = p to m
                }
            }
        }
        return pickHealthy ?: pickCooled
    }

    /** P2-6: a single shared Random instead of Math.random(), so a draw is
     *  testable (tests inject a seeded rng). v1.4.3: the Thompson sampler is
     *  gone (the ONE auto strategy is Test-all results); the field stays for
     *  the seeded tests. */
    @Volatile var rng: java.util.Random = java.util.Random()

    /** C26 r3: the chain walks DEEP-COPY provider snapshots
     *  (providersSnapshot(true)) — a cursor write on the copy never reached
     *  the live row, so config.json kept the position from whenever a save
     *  last happened to run. Write through to the live row (never
     *  double-write when the row IS the copy) and save. */
    private fun persistKeyCursor(p: Provider, idx: Int) {
        // C26 r4 (owner residue, Dec 16): the early return fired when the
        // chain COPY already held idx — but the LIVE row can have diverged
        // (another send, an editor write), and the early return then skipped
        // the write-through AND the save, so config.json kept the stale
        // position. Write the live row whenever it differs; save only when
        // something actually changed.
        // C2 r4: keyCursorIdx writes take the provider monitor (the
        // live-row write nests Store.providers -> provider, the same
        // order providersSnapshot(deep) takes).
        var dirty = synchronized(p) {
            val d = p.keyCursorIdx != idx
            if (d) p.keyCursorIdx = idx
            d
        }
        synchronized(Store.providers) {
            Store.providers.firstOrNull { it.id == p.id }?.let { live ->
                if (live !== p) synchronized(live) {
                    if (live.keyCursorIdx != idx) {
                        live.keyCursorIdx = idx
                        dirty = true
                    }
                }
            }
        }
        if (dirty) Store.save()
    }

    /** v1.2.0: the key index for this attempt — the cursor walks the key
     *  list, skipping cooled and quota-exhausted keys. When every key is
     *  parked it returns the cursor slot anyway; the attempt fails and the
     *  candidate moves on. */
    fun pickKey(p: Provider, tried: Set<Int>? = null): Int {
        // R2-A P1-1: a live row with this id means the provider is back
        // (restore/re-add after a delete) — its parks count again. A
        // snapshot whose row is gone keeps the tombstone, so the attempt
        // it is about to make cannot recreate parks after it fails.
        if (forgottenProviders.contains(p.id) &&
            synchronized(Store.providers) { Store.providers.any { it.id == p.id } })
            synchronized(parkLock) { forgottenProviders.remove(p.id) }
        val n = p.keys.size
        if (n == 0) return 0
        val start = (keyCursor[p.id]
            // P2-C#26: fall back to the persisted per-provider cursor.
            ?: if (p.keyCursorIdx in 0 until n) p.keyCursorIdx else 0
        ).coerceIn(0, n - 1)
        // C26 r3: a persisted cursor past the key list (keys deleted) reset
        // only in memory before — the stale value survived the next restart.
        if (keyCursor[p.id] == null && p.keyCursorIdx >= n) persistKeyCursor(p, 0)
        val now = System.currentTimeMillis()
        for (off in 0 until n) {
            val i = (start + off) % n
            // P1-26: a key that already failed this send is never re-picked —
            // the cursor alone could not guarantee it (a 429 used to park
            // nothing and keep handing back key 1 forever).
            if (tried != null && i in tried) continue
            // P2-B: a blank slot (an emptied key row) was pickable — every
            // send on it went out with no Authorization and failed.
            if (p.keys[i].isBlank()) continue
            if ((keyCool[parkKey(p.id, p.keys[i])] ?: 0L) > now) continue
            // C26 r4 (owner residue): an AUTH-parked key is not pickable
            // either — the send must never go out on a key we already know
            // is invalid, even if a later overwrite cleared its time-cool
            // without the park. The fallback below still hands back a
            // parked slot when every slot is parked, so the all-cooled
            // last-resort attempt survives.
            if ((keyAuthPark[parkKey(p.id, p.keys[i])] ?: 0L) > now) continue
            if (!keyQuotaLeft(p, i)) continue
            keyCursor[p.id] = i
            // P2-C#26: the cursor position survives restarts now (stored on
            // the provider, which config.json persists).
            // C26 r3: the write landed on the chain COPY only and this path
            // never saved — persist through to the live row.
            persistKeyCursor(p, i)
            return i
        }
        // P2-B: nothing usable — advance the cursor anyway so the next
        // attempt does not start on the same slot forever.
        // P2-C#26: the fallback used to return the cursor slot itself, which
        // can be a BLANK row (an emptied key) — the send then went out with
        // no Authorization. Walk to the first non-blank slot; its cooldown
        // still stands, so the attempt fails and the chain moves on.
        // C26 r2 (Muse, Dec 15): the first non-blank slot can also be an
        // AUTH-PARKED or quota-dead key — a send we already know fails.
        // Prefer a non-blank slot that is neither (earliest cooldown expiry
        // first); only when every non-blank slot is parked or out of quota
        // fall back to the first non-blank one.
        var fb = -1
        var best = -1
        var bestCool = Long.MAX_VALUE
        for (i in 0 until n) {
            if (p.keys[i].isBlank()) continue
            if (fb < 0) fb = i
            if ((keyAuthPark[parkKey(p.id, p.keys[i])] ?: 0L) > now) continue
            if (!keyQuotaLeft(p, i)) continue
            val exp = keyCool[parkKey(p.id, p.keys[i])] ?: 0L
            if (exp < bestCool) { bestCool = exp; best = i }
        }
        val pick = if (best >= 0) best else fb
        keyCursor[p.id] = ((if (pick >= 0) pick else start) + 1) % n
        // C26 r2: persist the cursor — the position survived restarts only
        // when something else happened to save the config.
        // C26 r3: the write landed on the chain COPY only, and an all-blank
        // key list advanced the persisted cursor into a blank slot — write
        // through to the live row, and only when a usable slot exists.
        if (pick >= 0) persistKeyCursor(p, keyCursor[p.id]!!)
        // C26 r4 (owner residue): an ALL-blank key list — no non-blank slot
        // exists, so the old `start` return handed the caller a BLANK row
        // and the send/probe went out with no Authorization. Report -1; the
        // callers skip the attempt instead of sending keyless.
        return if (pick >= 0) pick else -1
    }

    /** v1.2.0: true when some key of p is neither cooled nor out of quota —
     *  decides whether a failed attempt rotates to the next key or the next
     *  provider. */
    fun keyAvailable(p: Provider): Boolean {
        val now = System.currentTimeMillis()
        for (i in p.keys.indices) {
            // P2-C#26: a blank slot (an emptied key row) is not availability —
            // keyAvailable used to count it, so a provider whose every key was
            // an empty row ranked healthy and burned chain slots.
            if (p.keys[i].isBlank()) continue
            if ((keyCool[parkKey(p.id, p.keys[i])] ?: 0L) > now) continue
            // C26 r4 (owner residue): an auth-parked key is not availability
            // either — the park must count on its own, not only while the
            // time-cool entry happens to ride along with it.
            if ((keyAuthPark[parkKey(p.id, p.keys[i])] ?: 0L) > now) continue
            if (!keyQuotaLeft(p, i)) continue
            return true
        }
        return false
    }

    /** v1.2.0: count one successful request against the key that served it. */
    fun noteUse(c: Candidate, keyIdx: Int) {
        // R2-A P1-1: the serving key is identified by VALUE from the
        // attempt's snapshot. If the key list was edited mid-flight, the
        // park cleared and the per-key counter charged are the serving
        // key's own — never the different key now sitting in its old
        // slot. A serving key that is no longer on the live row clears
        // only its own (inert) park and charges no live per-key counter.
        val servedKey = c.p.keys.getOrNull(keyIdx)
        // A27 r3: the serving key just proved itself — any auth marker or
        // park left on it is stale and must not block a later clearCool
        // or pickKey fallback.
        if (servedKey != null) synchronized(parkLock) {
            keyAuthPark.remove(parkKey(c.p.id, servedKey))
            keyCool.remove(parkKey(c.p.id, servedKey))
        }
        val today = todayUTC()
        // Muse residual C22 r2 (Dec 15): chain candidates wrap DEEP-COPY
        // snapshots of the provider (providersSnapshot(true)) — the usage
        // counters used to be bumped on the copy only and vanished at the
        // end of the send, so the live provider's daily quota never moved.
        // Keep the in-chain copy in step for the rest of this send AND write
        // through to the live row the config persists (never double-count:
        // bump the live row only when it is a different object).
        fun bump(p: Provider, byValue: Boolean) {
            // C2 r4 (owner residue, Dec 16): bump() ran with NO provider
            // monitor — racing an editor shrink it could index past the
            // cleared parallel lists, and racing deepCopy() it could
            // tear them. The whole bump lands under the same monitor
            // edit{}/deepCopy() use.
            synchronized(p) {
                p.syncKeyUsage()
                p.dailyUsed++
                // R2-A P1-1: on the LIVE row the charged slot is the one
                // holding the serving key's value NOW (it may have moved,
                // or been deleted — then no live slot is charged). The
                // snapshot copy keeps the attempt's own slot.
                val idx = if (byValue) {
                    if (servedKey == null) -1 else p.keys.indexOf(servedKey)
                } else keyIdx
                if (idx in 0 until p.keys.size) {
                    if (p.keyDay[idx] != today) {
                        p.keyDay[idx] = today
                        p.keyUsed[idx] = 0
                    }
                    p.keyUsed[idx]++
                }
            }
        }
        bump(c.p, false)
        synchronized(Store.providers) {
            Store.providers.firstOrNull { it.id == c.p.id }?.let { if (it !== c.p) bump(it, true) }
        }
        // C26 r2: the persisted counters survive a restart only if config
        // is saved — scheduleSave is debounced, so this is cheap per use.
        Store.save()
    }

    /** P1-3: expired cooldown entries used to sit in the maps forever. Drop
     *  them before every routing decision so the state stays small. */
    fun sweep(nowMs: Long = System.currentTimeMillis()) {
        // Follow-up: remove(key, value) — a bare remove(key) could delete a
        // FRESH cooldown another thread set for the same key between the
        // iterator read and the removal; the pair form only removes the
        // exact expired entry.
        for (e in modelCool.entries) if (e.value <= nowMs) modelCool.remove(e.key, e.value)
        for (e in providerCool.entries) if (e.value <= nowMs) providerCool.remove(e.key, e.value)
        for (e in keyCool.entries) if (e.value <= nowMs) keyCool.remove(e.key, e.value)
        for (e in keyAuthPark.entries) if (e.value <= nowMs) keyAuthPark.remove(e.key, e.value)
    }

    fun isCool(c: Candidate): Boolean {
        val now = System.currentTimeMillis()
        if ((providerCool[c.p.id] ?: 0L) > now) return true
        if ((modelCool[c.p.id + "|" + c.model] ?: 0L) > now) return true
        // P2-B: a candidate whose every key is parked or exhausted ranked
        // like a healthy one and burned chain slots on guaranteed failures.
        // Keyless providers (no keys at all) are exempt — keyless is fine.
        if (c.p.keys.isNotEmpty() && !keyAvailable(c.p)) return true
        return false
    }

    /** P1-27/A27 r3: when a candidate becomes usable again (0 when it
     *  already is) — the all-cooled last-resort attempt goes to the
     *  candidate usable soonest. Provider and model parks must BOTH
     *  expire, but only ONE key must free up: the key component is the
     *  SOONEST per-key expiry, and only when every non-blank key is
     *  parked. (The old max-over-keys ranked a candidate usable in 90 s
     *  as parked for 24 h because another key carried a day-long auth
     *  park.) C26 r3 kept: a key's expiry is the LATER of its time-cool
     *  and its auth park — an auth park can outlive the keyCool entry a
     *  later rate limit overwrote, and that key is not free at 90 s. */
    fun coolUntil(c: Candidate): Long {
        val now = System.currentTimeMillis()
        var u = maxOf(providerCool[c.p.id] ?: 0L,
            modelCool[c.p.id + "|" + c.model] ?: 0L)
        if (u <= now) u = 0L
        val slots = c.p.keys.indices.filter { c.p.keys[it].isNotBlank() }
        if (slots.isNotEmpty()) {
            // C26 r4 (owner residue): a key with no daily quota left is not
            // free when its time-cool expires — it stays dead until the UTC
            // day rolls over and resetDay() zeroes the counters. coolUntil
            // used to read a quota-dead key's expiry as 0, so a quota-dead
            // candidate ranked usable-instantly, won the last-resort race
            // and burned the one attempt on a guaranteed 429.
            val midnight = nextUtcMidnight()
            val expiries = slots.map { i ->
                val base = maxOf(keyCool[parkKey(c.p.id, c.p.keys[i])] ?: 0L,
                    keyAuthPark[parkKey(c.p.id, c.p.keys[i])] ?: 0L)
                if (keyQuotaLeft(c.p, i)) base else maxOf(base, midnight)
            }
            if (expiries.all { it > now }) u = maxOf(u, expiries.min())
        }
        return u
    }

    /** C26 r4: when the per-key daily quota resets — the next UTC midnight,
     *  the moment resetDay() zeroes the counters. */
    private fun nextUtcMidnight(): Long {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        cal.time = java.util.Date()
        cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** P1-27: the all-cooled last resort picks the candidate whose park
     *  expires soonest. C26 r3: prefer one whose keys can actually attempt —
     *  a candidate whose every key is auth-parked used to win the expiry
     *  race and burn the one last-resort attempt on a guaranteed 401.
     *  A27 r3: when ONLY auth-parked candidates remain, the soonest still
     *  wins and clearCool frees exactly one of its keys for the attempt. */
    fun lastResortPick(cands: List<Candidate>): Candidate? {
        if (cands.isEmpty()) return null
        val usable = cands.filter { it.p.keys.isEmpty() || keyAvailable(it.p) }
        val pool = if (usable.isNotEmpty()) usable else cands
        var pick = pool[0]
        for (c in pool) if (coolUntil(c) < coolUntil(pick)) pick = c
        return pick
    }

    /** P1-27/A27 r3: make ONE all-cooled last-resort attempt possible with
     *  the smallest possible side effect. Clears this candidate's model park
     *  and frees exactly ONE key — the soonest-expiring non-auth parked key;
     *  if every key is auth-parked, the soonest auth park (that attempt is
     *  the point of the last resort: one real try beats a blind error, and
     *  its failure re-parks). The provider park and every sibling key/model
     *  park stay standing — the old blanket clear un-cooled the whole
     *  provider. ChatClient bypasses isCool for the picked candidate only,
     *  so a standing provider park no longer blocks the attempt. A key
     *  counts as parked by the later of its time-cool and auth park
     *  (C26 r3), and freeing a key removes both entries. */
    fun clearCool(c: Candidate) {
        // R2-A P1-1: park reads/removal by key value, under parkLock so
        // the freed key is the one whose expiry was read.
        synchronized(parkLock) {
            modelCool.remove(c.p.id + "|" + c.model)
            val now = System.currentTimeMillis()
            val slots = c.p.keys.indices.filter { c.p.keys[it].isNotBlank() }
            if (slots.isEmpty()) return
            fun expiry(i: Int) = maxOf(keyCool[parkKey(c.p.id, c.p.keys[i])] ?: 0L,
                keyAuthPark[parkKey(c.p.id, c.p.keys[i])] ?: 0L)
            if (slots.any { expiry(it) <= now }) return
            val nonAuth = slots.filter {
                (keyAuthPark[parkKey(c.p.id, c.p.keys[it])] ?: 0L) <= now }
            val pool = if (nonAuth.isNotEmpty()) nonAuth else slots
            val pick = pool.minByOrNull { expiry(it) } ?: return
            keyCool.remove(parkKey(c.p.id, c.p.keys[pick]))
            keyAuthPark.remove(parkKey(c.p.id, c.p.keys[pick]))
        }
    }

    /** v1.3.7 item 39: permanent dead-model registry. P1-4: keyed by provider
     *  ID — the old provider-NAME keying orphaned the list on a rename and
     *  made two same-named providers share one list. A model the provider
     *  answers "does not exist" for is not busy — a cooldown would just
     *  re-try it every 90 s and burn ~13 s per message walking the dead
     *  chain. Dead models are skipped by the router until the user
     *  refreshes that provider's model list in the Providers screen. */
    fun isDead(c: Candidate): Boolean =
        synchronized(Store.settings.deadModels) {
            Store.settings.deadModels[c.p.id]?.contains(c.model) == true
        }

    fun markDead(c: Candidate) {
        val added = synchronized(Store.settings.deadModels) {
            val set = Store.settings.deadModels.getOrPut(c.p.id) { LinkedHashSet() }
            set.add(c.model)
        }
        if (added) {
            Store.log("failover: disabled " + c.p.name + " / " + c.model +
                " (the provider says this model does not exist — removed until the model list is refreshed)")
            Store.save()
        }
    }

    /** A successful model-list fetch wipes the dead list for that provider. */
    fun clearDead(providerId: String) {
        val removed = synchronized(Store.settings.deadModels) {
            Store.settings.deadModels.remove(providerId)
        }
        if (removed != null) Store.save()
    }

    /** A27 r4 (owner residue, Dec 16): editing the key list used to hand
     *  a freshly entered key the old slot's 24 h auth park, and deleting
     *  a key shifted every later park onto a different key.
     *  R2-A P1-1 (Dec 16): parks are keyed by key VALUE now, so an edit
     *  only drops the parks of keys that left the list — a park follows
     *  its own key to any slot, a replaced/added key starts unparked, a
     *  deleted key's park dies with it. The whole cleanup runs under
     *  parkLock, the same lock cool() parks under: a concurrent cool()
     *  for a key that stays in the list lands either before the cleanup
     *  (kept, by value) or after it (added, by value) — never lost in a
     *  collect/remove/reinsert. When the key SET changes, the
     *  provider-level park (the single-key auth park, or the all-keys
     *  park) also clears — the user just fixed the key that caused it —
     *  and the rotation cursor restarts so the new primary is tried
     *  first. An unchanged list (a name/model-only save) touches
     *  nothing. */
    fun onKeysEdited(providerId: String, oldKeys: List<String>,
                     newKeys: List<String>) {
        if (oldKeys == newKeys) return
        val setChanged = oldKeys.toSet() != newKeys.toSet()
        synchronized(parkLock) {
            val keep = newKeys.toSet()
            val prefix = parkPrefix(providerId)
            for (k in keyCool.keys)
                if (k.startsWith(prefix) && k.substring(prefix.length) !in keep)
                    keyCool.remove(k)
            for (k in keyAuthPark.keys)
                if (k.startsWith(prefix) && k.substring(prefix.length) !in keep)
                    keyAuthPark.remove(k)
            if (setChanged) {
                providerCool.remove(providerId)
                keyCursor.remove(providerId)
            }
        }
        // P2-1 (recheck part 3): the PERSISTED cursor must restart too —
        // only the in-memory cursor was dropped, so pickKey() fell back
        // to the live row's keyCursorIdx and a fresh primary at slot 0
        // was skipped for the stale slot. Callers save right after
        // (editor/import), which persists the reset.
        if (setChanged) synchronized(Store.providers) {
            Store.providers.firstOrNull { it.id == providerId }?.let { live ->
                synchronized(live) { live.keyCursorIdx = 0 }
            }
        }
    }

    /** P2-2 (recheck part 3): the endpoint identity changed (baseUrl
     *  edited, keys unchanged) — parks and the dead-model registry were
     *  earned against the OLD endpoint and must not carry over: fixing
     *  a wrong URL with the same key could stay auth-parked for 24 h.
     *  Stats and per-model params stay (same provider, same models). */
    fun onEndpointChanged(providerId: String) {
        synchronized(parkLock) {
            providerCool.remove(providerId)
            keyCursor.remove(providerId)
            val prefix = parkPrefix(providerId)
            for (k in keyCool.keys) if (k.startsWith(prefix)) keyCool.remove(k)
            for (k in keyAuthPark.keys) if (k.startsWith(prefix)) keyAuthPark.remove(k)
            val mprefix = providerId + "|"
            for (k in modelCool.keys) if (k.startsWith(mprefix)) modelCool.remove(k)
        }
        synchronized(Store.settings.deadModels) {
            Store.settings.deadModels.remove(providerId)
        }
        synchronized(Store.settings.comboLock) {
            val mprefix = providerId + "|"
            Store.settings.comboResults.keys.removeAll { it.startsWith(mprefix) }
            Store.settings.comboResultDetails.keys.removeAll { it.startsWith(mprefix) }
        }
        synchronized(Store.providers) {
            Store.providers.firstOrNull { it.id == providerId }?.let { live ->
                synchronized(live) { live.keyCursorIdx = 0 }
            }
        }
    }

    /** A27 r4: a deleted provider's parks/markers/cursor die with it —
     *  they used to linger keyed by an id a restored row could reuse.
     *  R2-A P1-1: the tombstone also stops an in-flight attempt that
     *  fails after the delete from recreating parks for the deleted id. */
    fun forgetProvider(providerId: String) {
        synchronized(parkLock) {
            forgottenProviders.add(providerId)
            forgetGen[providerId] = (forgetGen[providerId] ?: 0L) + 1L
            providerCool.remove(providerId)
            keyCursor.remove(providerId)
            val prefix = parkPrefix(providerId)
            for (k in keyCool.keys) if (k.startsWith(prefix)) keyCool.remove(k)
            for (k in keyAuthPark.keys) if (k.startsWith(prefix)) keyAuthPark.remove(k)
            val mprefix = providerId + "|"
            for (k in modelCool.keys) if (k.startsWith(mprefix)) modelCool.remove(k)
        }
        // P2-2 (recheck part 3): the PERSISTED per-id state dies with
        // the provider too — deadModels, Test-all results/details,
        // per-model params and stats used to linger keyed by an id a
        // restored row could reuse.
        synchronized(Store.settings.deadModels) {
            Store.settings.deadModels.remove(providerId)
        }
        synchronized(Store.settings.comboLock) {
            val mprefix = providerId + "|"
            Store.settings.comboResults.keys.removeAll { it.startsWith(mprefix) }
            Store.settings.comboResultDetails.keys.removeAll { it.startsWith(mprefix) }
        }
        synchronized(Store.modelParams) {
            Store.modelParams.keys.removeAll { it.startsWith(providerId + ":") }
        }
        Store.stats.remove(providerId)
    }

    /** P1-4: one-time migration of the old name-keyed registry onto provider
     *  ids, run from Store.load. A key that is not a provider id moves to
     *  the FIRST provider carrying that name; a name no provider carries is
     *  dropped with a log line. Idempotent — id keys pass through
     *  untouched — and persisted in the new keying only. */
    fun migrateDeadModels() {
        val dm = Store.settings.deadModels
        var changed = false
        val moves = ArrayList<Pair<Provider, MutableSet<String>>>()
        val ps = Store.providersSnapshot(true)
        // P1-33: the registry is read by chat threads and written here + by
        // markDead — all access under one lock (CME).
        synchronized(dm) {
        val iter = dm.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (ps.any { it.id == e.key }) continue
            val p = ps.firstOrNull { it.name == e.key }
            if (p == null) {
                Store.log("dead models: dropped '" + e.key +
                    "' — no provider carries that name any more")
            } else {
                moves.add(p to e.value)
            }
            iter.remove()
            changed = true
        }
        }
        // P1-33 r2 (Muse, Dec 15): the migration tail wrote into dm outside
        // the lock — getOrPut/addAll now run under it.
        synchronized(dm) {
        for ((p, set) in moves) {
            dm.getOrPut(p.id) { LinkedHashSet() }.addAll(set)
            Store.log("dead models: migrated " + p.name + " entries to the provider id")
        }
        } // synchronized(dm)
        if (changed) Store.save()
    }

    /** Muse residual A34/C30 (Dec 15): ONE status-code extractor that cool()
     *  and retryable() both use, so classification agrees. Order: a code the
     *  message STARTS with ("401 — upstream HTTP/1.1 500" is a 401; an
     *  optional leading "error" is allowed), then a status line
     *  (HTTP/1.1 429), then an http/status/code-prefixed code anywhere. The
     *  old first-bare-3-digit-anywhere fallback is gone — a number in the
     *  prose ("quota resets in 500 s") is not a status. */
    internal fun statusCode(msg: String, allowBare: Boolean = false): String? {
        // C30 r3 (owner residue, Dec 15): the code the message STARTS with is
        // the app's own classification ("401 — upstream HTTP/1.1 500" is a
        // 401 wearing a wrapped upstream body) — it must win over a status
        // line that only appears later in the body, or the wrapped inner
        // code hijacks the verdict. A bare status line ("HTTP/1.1 429") does
        // not start with a code, so it still falls through to the status-line
        // form below.
        // A34 r2: an anchored or http/status/code-prefixed number counts
        // only with status shape after it — a separator, end of text, or a
        // known status phrase. "500 words exceeds the limit" and "your
        // code 500 words allowance" are prose, not a 500. The status-line
        // form (HTTP/1.1 429) needs no tail: it is unambiguous. allowBare
        // now defaults FALSE (both production callers already passed
        // false); the bare-anywhere fallback survives only for explicit
        // opt-in, guarded both sides so "500-ish"/"gpt-4-0613" never count.
        // A34 r4 (owner residue, Dec 16): a comma/dot/hyphen directly
        // followed by a DIGIT is a number, not a separator — "500,000
        // tokens exceeds…" and "400.5 …" are prose quantities, and
        // "code 500,000 words" likewise. The separator forms need a
        // non-digit (or end of text) after the punctuation.
        val tail = "(?=\\s*(?:—|:|\\)|$|[-.,](?!\\d))|\\s+(?:too many|unauthorized|forbidden|" +
            "not found|bad request|bad gateway|internal|service unavailable|gateway|" +
            "request timeout|too early|payment|rate[ -]limit|overloaded|busy|conflict|" +
            "gone|unprocessable|precondition|locked|upgrade required|bad|invalid|error|" +
            "failed|failure|rejected|denied|expired|missing|unknown|unavailable|timeout|" +
            "timed|limit|quota|exceeded|insufficient)\\b)"
        // C30 r4 (owner residue, Dec 16): the FIRST/outermost code
        // wins in every wrapping shape. The status-line pattern used
        // to run before the prefixed one, so "HTTP 401 — upstream
        // HTTP/1.1 500" classified as the inner 500; "[401] upstream
        // HTTP/1.1 500", "(401) …", "401 upstream HTTP/1.1 500" and
        // "status: 401 upstream …" all fell through to the inner code
        // too (bracketed codes were not anchored, and "upstream" was
        // not an accepted tail word). Anchored now allows one bracket
        // pair around the code, the tail accepts "upstream" when a
        // status line actually follows, and the prefixed form runs
        // BEFORE the bare status-line form (a status line alone,
        // "HTTP/1.1 429", still falls through: the prefixed pattern
        // needs digits right after http/status/code).
        val tailUp = "(?=\\s+upstream\\b(?=[^.]*https?/\\d))"
        Regex("(?i)^(?:error\\b)?[:\\s]*[\\[({<]?(?<![\\w-])(\\d{3})(?![\\w-])" +
            "[\\])}>]?(?:" + tail + "|" + tailUp + ")")
            .find(msg)?.let { return it.groupValues[1] }
        Regex("(?i)\\b(?:http|status|code)\\s*[:=]?\\s*(\\d{3})(?!\\d)" +
            "(?:" + tail + "|" + tailUp + ")")
            .find(msg)?.let { return it.groupValues[1] }
        Regex("(?i)https?/\\d(?:\\.\\d)?\\s+(\\d{3})").find(msg)?.let { return it.groupValues[1] }
        if (allowBare)
            Regex("(?<![\\w-])\\d{3}(?![\\w-])").find(msg)?.let { return it.value }
        return null
    }

    /** Read the failure text and park the failed candidate for a while.
     *  Auth problems cool the whole provider; quota/credit problems cool the
     *  model for longer than a plain busy spike. */
    /** v1.2.0: park the failed attempt. With several keys an auth or quota
     *  failure parks only the offending key (keyIdx >= 0) and the cursor
     *  advances; the provider itself parks only when every key is bad. */
    fun cool(c: Candidate, err: String, keyIdx: Int = -1) {
        val now = System.currentTimeMillis()
        val m = err.lowercase()
        // P2-B: the code used to be cut before the em dash — an error that
        // reads "HTTP 401 — ..." gave code "HTTP 401", which never matched
        // "401", so auth failures fell into the generic model-cooldown
        // branch instead of parking the key.
        // P2-C#30: the code used to come from the first "http NNN" anywhere —
        // "Error: 429 too many requests" (no http prefix) fell to the pre-dash
        // token and cooled generically instead of parking the key. Now:
        // status-line form first (HTTP/1.1 429), then any http-prefixed code,
        // then the same bare 3-digit code retryable() uses — cooling and
        // classification agree on the same code.
        // Muse residual C30/A34 (Dec 15): ONE shared extractor — cool() and
        // retryable() classify the same message the same way. The bare
        // anywhere-fallback is gone: "401 — upstream HTTP 500" is a 401,
        // and a number in the prose is not a status code.
        // Muse residual C30 r2 (Dec 15): cool() still passed allowBare=true
        // while retryable() passed false — a bare number in the prose
        // ("retry in 500 s") classified the failure for cooling but not for
        // retrying, so the two disagreed. Both read the same structured
        // extractor now; the anchored start form still classifies
        // "Error: 429 ..." and "HTTP 401 — ..." without the bare fallback.
        val code = statusCode(err, allowBare = false) ?: err.substringBefore(" —").trim()
        // P2-12 (recheck part 3): honour the provider's Retry-After
        // (ChatClient appends "(retry after Ns)") — a 429 used to park
        // 90 s regardless of a 10-minute ask, so the chain re-hammered
        // it. Clamped: never below the busy park, never past the quota park.
        val retryAfterMs = Regex("(?i)retry[- ]after:?\\s*(\\d+)\\s*s?\\b")
            .find(err)?.groupValues?.get(1)?.toLongOrNull()
            ?.let { (it * 1000L).coerceIn(LIMIT_COOL_MS, DAY_COOL_MS) }
        // v1.3.7 item 39: a permanent "model does not exist" answer parks the
        // model for good instead of a 90 s cooldown.
        // P1-34/A34: the MODEL must be the subject of the not-exist phrase.
        // A34 r2: the old [^.]{0,60} window matched "model gpt-x: API key
        // does not exist" (subject is the KEY) and contains(modelId) matched
        // substrings ("llama-3" inside a "llama-3.1-405b" error; a short id
        // like "chat" matched any prose). Now: tight subject patterns only —
        // "model <phrase>" with no id, or "model <THIS id> <phrase>" with
        // the id as a whole token (an id token naming a DIFFERENT model
        // never dead-marks this one) — and an auth code (401/403) never
        // dead-marks; it parks the key below.
        val deadPhrase = "(?:does not exist|not found|is invalid|is unavailable|answers only)"
        val idPat = Regex.escape(c.model.lowercase())
        // A34 r4 (owner residue, Dec 16): the subject is still not
        // always the model. "400 — invalid model parameter: temperature"
        // matched (invalid + model) and permanently dead-marked the
        // model over a parameter error; "endpoint not found for model
        // gpt-x" matched the deadPhrase-then-id pattern over a routing
        // error. A parameter/endpoint subject never dead-marks now:
        // the adjective pattern refuses a parameter noun after "model",
        // and the deadPhrase-then-id pattern refuses a non-model
        // subject before the phrase (or inside the gap to the id).
        val nonModelNoun = "(?:parameter|parameters|param|params|argument|" +
            "arguments|option|options|setting|settings|field|fields|" +
            "config|configuration|endpoint|route|path|url|header|key|" +
            "token|account|provider|deployment|resource|file|page)"
        val phraseThenId = Regex("(?i)\\b" + deadPhrase +
            "\\b([^.]{0,30})(?<![\\w./-])" + idPat + "(?![\\w./-])")
            .findAll(m).any { hit ->
                val before = m.substring(maxOf(0, hit.range.first - 40),
                    hit.range.first)
                !Regex("(?i)\\b" + nonModelNoun + "\\b").containsMatchIn(before) &&
                    !Regex("(?i)\\b" + nonModelNoun + "\\b")
                        .containsMatchIn(hit.groupValues[1])
            }
        val modelSubject =
            Regex("(?i)\\bmodels?\\s+(?:id\\s+)?" + deadPhrase + "\\b")
                .containsMatchIn(m) ||
            Regex("(?i)\\bmodels?\\s+(?:id\\s+)?['\"`]?" + idPat +
                "(?![\\w./-])['\"`]?\\s*:?\\s*" + deadPhrase + "\\b")
                .containsMatchIn(m) ||
            Regex("(?i)\\b(no such|unknown|invalid|nonexistent)\\s+models?\\b" +
                "(?!\\s*[:\\-]?\\s*" + nonModelNoun + "\\b)").containsMatchIn(m) ||
            Regex("(?i)(?<![\\w./-])" + idPat + "(?![\\w./-])\\s*['\"`]?\\s*:?\\s*" + deadPhrase + "\\b")
                .containsMatchIn(m) ||
            phraseThenId
        if (c.model.isNotBlank() && code != "401" && code != "403" && modelSubject &&
            !forgottenProviders.contains(c.p.id) &&
            (m.contains("does not exist") || m.contains("answers only") ||
                m.contains("no such model") || m.contains("unknown model") ||
                m.contains("not found") || m.contains("invalid") ||
                m.contains("unavailable"))) {
            markDead(c)
            return
        }
        // R2-A P1-1: resolve the attempt against the LIVE row. The
        // attempted key is identified by value from the snapshot; if the
        // list was edited mid-flight, parks land on that key's own value
        // (inert if it left the list) and provider/cursor decisions read
        // the live list — a fresh replacement key is never parked or
        // skipped for the old key's failure. No live row and no
        // tombstone = an unregistered/temp candidate: snapshot rules.
        val genAtStart = forgetGen[c.p.id] ?: 0L
        val attemptedKey = c.p.keys.getOrNull(keyIdx)
        val liveRow = synchronized(Store.providers) {
            Store.providers.firstOrNull { it.id == c.p.id }
        }
        val live = liveRow?.deepCopy()
        val liveKeys = live?.keys ?: c.p.keys
        val attemptedLive = attemptedKey == null || attemptedKey in liveKeys
        val keysUnchanged = live == null || liveKeys == c.p.keys
        val multi = keyIdx >= 0 && attemptedKey != null && liveKeys.size > 1
        // Deleted before (tombstone, no live row) or during this call
        // (generation moved): recreate nothing for the deleted id.
        fun deleted(): Boolean =
            (forgetGen[c.p.id] ?: 0L) != genAtStart ||
                (live == null && forgottenProviders.contains(c.p.id))
        if (deleted()) return
        if (live != null) synchronized(parkLock) { forgottenProviders.remove(c.p.id) }
        // Cursor advance + persist happen AFTER parkLock is released
        // (persistKeyCursor takes Store.providers; the import path takes
        // parkLock under Store.providers — the order must not invert).
        var advanceCursorTo = -1
        synchronized(parkLock) {
            if (deleted()) return
            when {
                // P1-34: only a real bot wall parks the provider for 24 h — an
                // error that merely mentions Cloudflare (a body passing through a
                // CF edge) used to trigger the same 24 h park.
                code == "401" || code == "403" || m.contains("just a moment") ||
                    m.contains("cf-chl") || m.contains("attention required") ||
                    m.contains("cloudflare ray id") -> {
                    if (attemptedKey != null && !attemptedLive) {
                        // The failed key already left the live list: park
                        // its own value only; the fresh key(s) that
                        // replaced it stay attemptable.
                        keyCool[parkKey(c.p.id, attemptedKey)] = now + AUTH_COOL_MS
                        keyAuthPark[parkKey(c.p.id, attemptedKey)] = now + AUTH_COOL_MS
                    } else if (multi) {
                        keyCool[parkKey(c.p.id, attemptedKey!!)] = now + AUTH_COOL_MS
                        // Muse residual A27 (Dec 15): remembered so clearCool
                        // never un-parks an auth-failed key.
                        keyAuthPark[parkKey(c.p.id, attemptedKey)] = now + AUTH_COOL_MS
                        if (keysUnchanged) advanceCursorTo = (keyIdx + 1) % liveKeys.size
                        if (!keyAvailable(live ?: c.p)) providerCool[c.p.id] = now + AUTH_COOL_MS
                    } else providerCool[c.p.id] = now + AUTH_COOL_MS
                }
                // P1-34: month/daily count only when they name a quota — a
                // message that merely contains the word ("last month's chat")
                // never parked the provider.
                code == "402" || Regex("(?i)\\bexhaust(ed|ion)?\\b").containsMatchIn(m) ||
                    ((m.contains("daily") || m.contains("month")) &&
                        (m.contains("quota") || m.contains("limit") || m.contains("credit") ||
                            m.contains("exhausted") || m.contains("usage"))) -> {
                    // P2-2: 402/daily is an ACCOUNT problem, not a model one —
                    // a single-key provider cooled model-level let sibling models
                    // keep hammering the exhausted account. One key exhausted
                    // means the whole provider cools; with several keys the
                    // offending key parks and the provider joins it once no
                    // usable key is left. Durations unchanged.
                    if (attemptedKey != null && !attemptedLive) {
                        keyCool[parkKey(c.p.id, attemptedKey)] = now + DAY_COOL_MS
                        keyAuthPark.remove(parkKey(c.p.id, attemptedKey))
                    } else if (multi) {
                        keyCool[parkKey(c.p.id, attemptedKey!!)] = now + DAY_COOL_MS
                        keyAuthPark.remove(parkKey(c.p.id, attemptedKey)) // A27 r3: quota park, not auth
                        if (keysUnchanged) advanceCursorTo = (keyIdx + 1) % liveKeys.size
                        if (!keyAvailable(live ?: c.p)) providerCool[c.p.id] = now + DAY_COOL_MS
                    } else providerCool[c.p.id] = now + DAY_COOL_MS
                }
                else -> {
                    val parkMs = retryAfterMs ?: LIMIT_COOL_MS
                    modelCool[c.p.id + "|" + c.model] = now + parkMs
                    // P1-26: a rate-limit/busy failure on one key must not pin the
                    // cursor on it — park the key briefly and advance so the next
                    // pickKey starts PAST the failed key (429 on key 1 used to
                    // leave keys 2..n untouched within the same send).
                    if (attemptedKey != null && (multi || !attemptedLive)) {
                        keyCool[parkKey(c.p.id, attemptedKey)] = now + parkMs
                        keyAuthPark.remove(parkKey(c.p.id, attemptedKey)) // A27 r3: busy park, not auth
                        if (multi && keysUnchanged)
                            advanceCursorTo = (keyIdx + 1) % liveKeys.size
                    }
                }
            }
        }
        if (advanceCursorTo >= 0) {
            keyCursor[c.p.id] = advanceCursorTo
            persistKeyCursor(c.p, advanceCursorTo)
        }
    }

    /** Name of a provider currently parked for an auth problem, if any —
     *  used to give the retry a clear "fix the key" message. */
    fun authCoolProvider(): String? {
        val now = System.currentTimeMillis()
        for ((id, until) in providerCool) if (until > now) {
            Store.provider(id)?.let { return it.name }
        }
        return null
    }

    /** P2-12 (recheck part 3): auth-failure naming via the shared
     *  status extractor — startsWith("401") missed the empty-body
     *  shape "HTTP 401 — empty response body", so the final error
     *  stayed generic instead of naming the key problem. */
    fun isAuthFailure(msg: String): Boolean =
        statusCode(msg, allowBare = false) in setOf("401", "403")

    /** True when a failure is worth trying the next candidate for.
     *  P2-2: the pre-dash token counts as a code only when it IS a bare
     *  3-digit number — the old startsWith("5") matched any message whose
     *  first word merely began with 5 ("5xx-ish text", a server name...). */
    fun retryable(msg: String): Boolean {
        // Muse residual A22 r2 (Dec 15): a failure ChatClient already
        // identified as model-level carries the mark — fail over on the
        // structure, not on whether the payload happens to contain a
        // keyword.
        if (msg.contains(MODEL_FAIL_MARK)) return true
        val m = msg.lowercase()
        // P1-34 residual: the code came only from the pre-dash token, so
        // "Error: 429 too many requests" (no "code — text" shape) fell
        // through to keyword guessing. The first bare 3-digit code anywhere
        // wins; word boundaries keep it out of longer numbers.
        // Muse residual A34 (Dec 15): the shared extractor — the bare
        // anywhere-fallback let any 3-digit number in the prose classify
        // the message ("quota resets in 500 s" read as a 500).
        // Muse residual A34 (Dec 15): strict extraction — no bare-anywhere
        // fallback, so a number in the prose never classifies the message.
        val code = statusCode(m, allowBare = false) ?: m.substringBefore(" —").trim()
        val numeric = code.length == 3 && code.all { it in '0'..'9' }
        // P1-34: 408 (request timeout) and 425 (too early) are retryable too.
        if (numeric && (code == "429" || code == "402" || code == "404" ||
                code == "408" || code == "425" || code[0] == '5')) return true
        if (numeric && (code == "401" || code == "403")) return true  // skip this provider, try the next
        // Muse residual A22 (Dec 15): a refusal or a provider-error payload
        // is a MODEL-level failure, not a dead end — fail over to the next
        // candidate instead of hard-failing the whole send.
        // Muse residual A22 r2 (Dec 15): the keyword list missed ordinary
        // refusal phrasing ("I can't help with that", "I'm unable to
        // comply", "that request is disallowed") and malformed tool
        // arguments entirely, while bare harmful/violates/invalid-response
        // matched unrelated prose. Normalised refusal patterns + the exact
        // internal phrases now; the bare words are gone. A "policy
        // violation" is a refusal on THIS provider/account — another
        // candidate may serve it, exactly like a 402 billing failure —
        // so it fails over even when the sentence also mentions credit
        // (TestMain74 r2's old expectation is superseded, see A22.6).
        val norm = m.replace('\u2019', '\'').replace(Regex("\\s+"), " ")
        // P2-9 (recheck part 3): a malformed-request 400 naming a
        // parameter ("content_filter parameter is invalid") fails the
        // same way on every candidate — walking the chain only parks
        // each tried model/key. Never retryable, whatever else the
        // text mentions. (MODEL_FAIL_MARK above still wins: that mark
        // means WE classified it model-level, not the payload text.)
        if (Regex("\\b(invalid|unknown|unrecognized|unsupported|unexpected)\\s+(parameter|param|argument|field)\\b")
                .containsMatchIn(norm) ||
            Regex("\\b(parameter|param|argument|field)\\b[^.]{0,40}\\b(is invalid|invalid|not supported|unsupported|unknown)\\b")
                .containsMatchIn(norm)) return false
        if (norm.contains("malformed tool arguments") ||
            norm.contains("invalid response from provider")) return true
        val refusalPatterns = listOf(
            Regex("\\b(can't|cannot|can not|won't|will not|unable to|not able to|not permitted to)\\b[^.]{0,40}\\b(help|assist|comply|fulfil|fulfill|complete|provide|generate|answer|create|do that|with that|with this)\\b"),
            Regex("\\b(must decline|have to decline|i decline|decline to (help|assist|comply|provide|answer))\\b"),
            Regex("\\brefus(al|e|es|ed|ing)\\b"),
            Regex("\\b(disallowed|prohibited|not allowed)\\b"),
            Regex("\\b(content|safety|usage) policy\\b"),
            Regex("\\bagainst (our |the |my )?(policy|policies|guidelines)\\b"),
            Regex("\\bviolates? (our |the |my )?(policy|policies|guidelines|terms)\\b"),
            Regex("\\bpolicy violation\\b"),
            Regex("\\bmoderation\\b"),
            // Muse residual A22 r3 (Dec 16): unmarked moderation wordings
            // hard-failed on the numeric-4xx short-circuit below — "400 —
            // Your request was flagged", a bare content_filter code, and
            // "blocked by our safety filters" matched nothing. Contextual
            // forms only; bare harmful/violates stay out (A22 r2 rule).
            Regex("\\b(request|content|prompt|message|input|output) (was |is |has been )?flagged\\b"),
            // P2-9 (recheck part 3): blocking CONTEXT required — bare
            // "flagged by" / "content_filter" / "safety filters" matched
            // parameter errors and prose, failing over (and parking)
            // on a request that fails identically everywhere.
            Regex("\\bflagged by (our |the |an? )?(safety|content|moderation|policy|filter)\\b"),
            Regex("\\b(blocked|flagged|rejected|filtered) by (our |the )?(content[ _-]?filter|safety[ _-]?filters?|moderation)\\b"),
            Regex("\\b(content[ _-]?filter|safety[ _-]?filters?) (blocked|flagged|rejected|triggered)\\b"),
            Regex("\\b(finish_reason|finish reason|stop_reason|reason)\\s*[:=]?\\s*['\"]?content[ _-]?filter\\b"),
            Regex("\\bsafety system\\b"),
            Regex("\\bharmful (content|request|material|activity)\\b")
        )
        if (refusalPatterns.any { it.containsMatchIn(norm) }) return true
        // A34 r3: a numeric 4xx that is not in the retryable set above is a
        // request error — keyword guessing must not retry it ("400 quota
        // parameter invalid", a policy 400 mentioning cloudflare/resolve).
        // The refusal class above stays exempt (moderation 400s fail over).
        if (numeric && code[0] == '4') return false
        // P1-34: "rate" alone matched moderation/policy 400s and retried
        // them 12x — only "rate limit" (any spelling) is a rate limit.
        // A34 r3: contextual forms only — bare quota/exhaust/cloudflare/
        // resolve/insufficient/busy/capacity/concurrency/temporarily matched
        // unrelated prose ("exhaustive search unsupported", "insufficient
        // context length") and retried the whole chain.
        val kws = listOf("quota exceeded", "quota exhausted", "exceeded your quota",
            "quota limit", "quota reached", "overload",
            "temporarily unavailable", "no response in", "rate limit", "rate-limit", "ratelimit",
            "too many requests", "at capacity", "capacity exceeded", "no capacity",
            "concurrency limit", "concurrency exceeded",
            "just a moment", "cf-chl", "attention required", "cloudflare ray id",
            "cloudflare challenge", "insufficient credit", "insufficient balance",
            "insufficient quota", "insufficient funds",
            "failed to connect", "unreachable",
            "unable to resolve", "could not resolve", "failed to resolve",
            "name resolution", "timed out", "gateway timeout", "request timeout",
            "name or service not known",
            "unknown host", "connection refused", "network error",
            "internal server error",
            // C30 r4 (owner residue, Dec 16): code-less provider
            // phrasings that matched nothing — contextual forms only,
            // no re-broadening to bare quota/busy/resolve/timeout
            // ("operation timeout while idle" and "your credit
            // balance is shown in settings" stay non-retryable).
            "request limit reached", "credit balance too low",
            "credit balance is too low", "balance too low",
            "connection timeout", "read timeout", "socket timeout",
            "upstream timeout", "timeout exceeded", "timeout after",
            "timeout waiting",
            "unauthorized", "forbidden", "server busy", "service busy", "too busy",
            // P2-8 (recheck part 3): code-less transient transport
            // failures — a reset/broken pipe before any partial text
            // is exactly what failover is for; these matched nothing
            // and stopped Auto and the whole combo.
            "connection reset", "broken pipe", "socket closed",
            "unexpected end of stream", "stream was reset",
            "connection aborted", "software caused connection abort")
        if (kws.any { it in m }) return true
        // C30 r4: a bare "timeout" as the WHOLE failure (or its lead
        // word: "timeout", "timeout: …", "timeout — …") is the
        // provider's timeout verdict; the word buried in prose is not.
        if (Regex("(?i)^\\s*(error[:\\s]*)?timeout\\b\\s*($|[:—\\-])")
                .containsMatchIn(m)) return true
        return Regex("(?i)\\bexhaust(ed|ion)?\\b").containsMatchIn(m) ||
            Regex("(?i)\\bis busy\\b").containsMatchIn(m)
    }

    /** Test hook and future UI action: clear every cooldown. */
    fun reset() {
        modelCool.clear()
        providerCool.clear()
        keyCool.clear()
        keyAuthPark.clear()
        keyCursor.clear()
        forgottenProviders.clear()
        forgetGen.clear()
        // C26 r2 (Muse, Dec 15): the persisted per-provider cursor rides on
        // the Provider rows — clear it too, or the next pick starts exactly
        // where this reset was meant to erase.
        synchronized(Store.providers) {
            // C2 r4: provider monitor per row, as in resetDay.
            for (p in Store.providers) synchronized(p) { p.keyCursorIdx = 0 }
        }
        // C26 r3: the reset only rewrote memory — config.json kept the old
        // positions until some other save happened to run.
        Store.save()
    }
}
