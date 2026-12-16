package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** v1.0.0: imports provider keys from a FreeLLMAPI export. The exporter's
 *  exact shape is not published, so the parser is tolerant: a bare JSON array
 *  of provider rows, or an object holding a providers / keys / models array.
 *  A row needs a key (apiKey/key/token) and a base URL (baseUrl/endpoint/base)
 *  — when only a platform id is given, the base URL and display name come
 *  from our built-in catalog by fuzzy match. */
object KeyImport {
    // P2-7 (recheck part 3): import bounds — fetched models were
    // capped at 500 but key-import rosters/keys were neither deduped
    // within a row nor capped, and the merge walks were quadratic.
    const val MAX_IMPORT_PROVIDERS = 200
    const val MAX_IMPORT_KEYS = 64
    const val MAX_IMPORT_MODELS = 500

    /** P2-C#9: org.json's optString hands back the literal "null" when a
     *  JSON field is null — an alias sequence then let "null" win over a
     *  real value in a later field. Treat that literal as blank here. */
    internal fun nz(s: String): String = if (s == "null") "" else s

    /** Muse residual A17 r4 (Dec 15): the endpoint identity key. Scheme
     *  and host are case-insensitive and lowercased; the path, query and
     *  fragment are case-SENSITIVE and preserved — the old whole-URL
     *  lowercase collapsed https://h/V1 and https://h/v1 into one dialog
     *  line, so the second endpoint imported unseen. A default port
     *  (https 443 / http 80) and trailing path slashes do not make a
     *  different endpoint. No scheme: the text is preserved as-is (minus
     *  trailing slashes) rather than guessed at. */
    internal fun providerUrlKey(u: String): String {
        val t = u.trim()
        val schemeEnd = t.indexOf("://")
        if (schemeEnd <= 0) return t.trimEnd('/')
        val scheme = t.substring(0, schemeEnd).lowercase()
        val rest = t.substring(schemeEnd + 3)
        var authEnd = rest.length
        for (c in charArrayOf('/', '?', '#')) {
            val i = rest.indexOf(c)
            if (i >= 0 && i < authEnd) authEnd = i
        }
        val authority = rest.substring(0, authEnd)
        val tail = rest.substring(authEnd)
        val at = authority.lastIndexOf('@')
        val userinfo = if (at >= 0) authority.substring(0, at + 1) else ""
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        var host = hostPort
        var port = ""
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close >= 0) {
                host = hostPort.substring(0, close + 1)
                if (close + 1 < hostPort.length && hostPort[close + 1] == ':')
                    port = hostPort.substring(close + 2)
            }
        } else {
            val colon = hostPort.lastIndexOf(':')
            val after = if (colon >= 0) hostPort.substring(colon + 1) else ""
            if (colon >= 0 && after.isNotEmpty() && after.all { it.isDigit() }) {
                host = hostPort.substring(0, colon)
                port = after
            }
        }
        if ((scheme == "https" && port == "443") || (scheme == "http" && port == "80")) port = ""
        var pathEnd = tail.length
        for (c in charArrayOf('?', '#')) {
            val i = tail.indexOf(c)
            if (i >= 0 && i < pathEnd) pathEnd = i
        }
        val path = tail.substring(0, pathEnd).trimEnd('/')
        val suffix = tail.substring(pathEnd)
        return scheme + "://" + userinfo + host.lowercase() +
            (if (port.isEmpty()) "" else ":" + port) + path + suffix
    }

    private fun catalogBaseFor(platform: String): Pair<String, String>? {
        // P1-37: exact match after case/space/punctuation normalisation only.
        // The old substring checks matched platform "a" to Cerebras and "ai"
        // to Airforce — an imported key could be sent to the WRONG endpoint.
        // An unmatched platform is never guessed: the caller skips the row.
        val p = platform.lowercase().filter { it.isLetterOrDigit() }
        if (p.isEmpty()) return null
        for (e in FreeCatalog.ENTRIES) {
            val n = e.name.lowercase().filter { it.isLetterOrDigit() }
            if (n == p) return e.baseUrl to e.name
        }
        return null
    }

    /** Muse residual A17: `unverified` collects the base URLs the EXPORT ROW
     *  itself supplied (not resolved through the built-in catalog, not
     *  loopback) — https or not, nobody vouched for them. The caller shows
     *  them for one explicit confirmation before keys are stored; null keeps
     *  the old signature for existing callers and tests. */
    fun parse(text: String, unverified: MutableList<String>? = null): List<Provider> {
        val out = ArrayList<Provider>()
        if (text.isBlank()) return out
        val isObj = text.trimStart().startsWith("{")
        val root: JSONObject? = if (isObj) try { JSONObject(text) } catch (e: Exception) { null } else null
        val arr: JSONArray = when {
            !isObj -> try { JSONArray(text) } catch (e: Exception) { return out }
            else -> root?.optJSONArray("providers") ?: root?.optJSONArray("keys")
                ?: root?.optJSONArray("models") ?: return out
        }
        // model rosters live in rows without a key — inside the parsed array
        // and, for {"keys":[...],"models":[...]} exports, as a sibling array.
        val rosters = HashMap<String, LinkedHashSet<String>>()
        fun rosterFrom(a: JSONArray) {
            for (i in 0 until a.length()) {
                val r = a.optJSONObject(i) ?: continue
                // Muse residual C9 r2 (Dec 15): the roster pass read the
                // fields with raw nested optString — an explicit JSON null
                // came back as the literal string "null" and leaked into the
                // roster (and a null apiKey/baseUrl hid roster-only rows).
                // nz() already guards every other read; use it here too.
                val mid = sequenceOf(nz(r.optString("modelId", "")), nz(r.optString("model", "")),
                    nz(r.optString("id", ""))).firstOrNull { it.isNotBlank() } ?: ""
                val plat = nz(r.optString("platform"))
                if (mid.isNotBlank() && plat.isNotBlank() &&
                    nz(r.optString("apiKey")).isBlank() && nz(r.optString("baseUrl")).isBlank()) {
                    val l = rosters.getOrPut(plat) { LinkedHashSet() }
                    if (l.size < MAX_IMPORT_MODELS) l.add(mid)
                }
            }
        }
        rosterFrom(arr)
        if (root != null) root.optJSONArray("models")?.let { rosterFrom(it) }
        // P2-A: the O(n²) firstOrNull duplicate walk per row is an index map.
        val byKey = HashMap<String, Provider>()
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            // P2-28: optString's fallback is ignored when the field is
            // present-but-empty — the first NON-BLANK of the three names wins.
            val key = sequenceOf(nz(r.optString("apiKey", "")), nz(r.optString("key", "")),
                nz(r.optString("token", ""))).firstOrNull { it.isNotBlank() } ?: ""
            if (key.isBlank()) continue
            // P2-C#9: optString ignores its fallback when the field is
            // PRESENT-but-empty — the first non-blank alias wins for every
            // field, not just the key (P2-28).
            val plat = sequenceOf(nz(r.optString("platform", "")), nz(r.optString("name", "")),
                nz(r.optString("label", ""))).firstOrNull { it.isNotBlank() } ?: ""
            var baseUrl = sequenceOf(nz(r.optString("baseUrl", "")), nz(r.optString("endpoint", "")),
                nz(r.optString("base", ""))).firstOrNull { it.isNotBlank() } ?: ""
            val rowSuppliedUrl = baseUrl.isNotBlank()
            var name = sequenceOf(nz(r.optString("name", "")), nz(r.optString("label", "")), nz(plat))
                .firstOrNull { it.isNotBlank() } ?: ""
            if (baseUrl.isBlank()) {
                val hit = catalogBaseFor(plat) ?: continue
                baseUrl = hit.first
                if (name.isBlank()) name = hit.second
            }
            if (name.isBlank()) name = plat
            if (name.isBlank()) continue
            // P1-17: an imported baseUrl is auto-routed into chat — the name
            // comes straight from the export, so a hostile row labelled
            // "OpenAI" with a plain-HTTP endpoint would otherwise receive
            // every prompt silently. Plain HTTP is refused (loopback excepted,
            // for local dev servers); only https or a loopback URL imports.
            if (!baseUrl.startsWith("https://")) {
                val host = try { java.net.URI(baseUrl).host ?: "" } catch (e: Exception) { "" }
                val loopback = host == "localhost" || host == "127.0.0.1" ||
                    host == "::1" || host == "[::1]"
                if (!loopback) {
                    Store.log("key import: refused non-https endpoint for '" + name +
                        "' (" + (if (baseUrl.length > 40) baseUrl.substring(0, 40) else baseUrl) + ")")
                    continue
                }
            }
            // Muse residual A17: the endpoint the ROW itself supplied is not
            // vouched for by the catalog — the caller confirms it before a
            // key is stored there (loopback dev servers stay exempt).
            // Muse residual A17 r4 (Dec 15): a row-supplied URL that IS a
            // built-in catalog endpoint (same providerUrlKey) is vouched
            // for by the catalog — flagging it also disabled/skipped a
            // catalog-resolved row sharing that URL. A path-case variant
            // of a catalog URL keys differently and is still flagged.
            if (rowSuppliedUrl && unverified != null) {
                val host = try { java.net.URI(baseUrl).host ?: "" } catch (e: Exception) { "" }
                val loopback = host == "localhost" || host == "127.0.0.1" ||
                    host == "::1" || host == "[::1]"
                val catalogued = FreeCatalog.ENTRIES.any {
                    providerUrlKey(it.baseUrl) == providerUrlKey(baseUrl)
                }
                if (!loopback && !catalogued) unverified.add(baseUrl)
            }
            val modelSet = LinkedHashSet<String>()
            val ma = r.optJSONArray("models")
            if (ma != null) for (k in 0 until ma.length()) {
                if (modelSet.size >= MAX_IMPORT_MODELS) break
                val s = if (ma.isNull(k)) "" else ma.optString(k)
                if (s.isNotBlank()) modelSet.add(s)
            }
            for (m in rosters[plat] ?: emptySet()) {
                if (modelSet.size >= MAX_IMPORT_MODELS) break
                modelSet.add(m)
            }
            val models = ArrayList(modelSet)
            // v1.2.0: the same provider twice in the export is a second
            // account — the key joins the provider instead of the row being
            // dropped, so quota stacks across the keys.
            // P2-A: an index-map lookup instead of the O(n²) walk, and a
            // duplicate row's model list used to be dropped entirely — it
            // merges into the existing provider now.
            val dup = byKey[name + "\u0001" + baseUrl]
            if (dup != null) {
                if (dup.keys.size < MAX_IMPORT_KEYS && key !in dup.keys) dup.keys.add(key)
                val have = dup.models.toHashSet()
                for (m in models) {
                    if (dup.models.size >= MAX_IMPORT_MODELS) break
                    if (have.add(m)) dup.models.add(m)
                }
                dup.syncKeyUsage()
                continue
            }
            if (out.size >= MAX_IMPORT_PROVIDERS) break
            val np = Provider(UUID.randomUUID().toString().substring(0, 12), name, baseUrl, key, models)
            byKey[name + "\u0001" + baseUrl] = np
            out.add(np)
        }
        return out
    }
}
