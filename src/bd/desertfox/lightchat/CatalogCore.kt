package bd.desertfox.lightchat

import org.json.JSONArray
import org.json.JSONObject

/** v1.0.0: the pure half of the catalog sync — parsing the FreeLLMAPI feed
 *  (https://api.freellmapi.co/v1/latest) into chat-model rows. Kept free of
 *  Android types so the JVM suite can test it against real feed shapes. */
object CatalogCore {
    class Entry(val platform: String, val platformName: String, val modelId: String,
                val contextWindow: Long, val vision: Boolean, val tools: Boolean)

    class Catalog(val version: String, val syncedAt: Long, val platformCount: Int,
                  val modelCount: Int, val entries: List<Entry>)

    /** Tolerant parser over the live feed: keeps text (chat) models only —
     *  embeddings/audio/video/search rows are not served by this app. */
    fun parse(text: String): Catalog? {
        if (text.isBlank()) return null
        val j = try { JSONObject(text) } catch (e: Exception) { return null }
        val pa = j.optJSONArray("platforms") ?: return null
        val ma = j.optJSONArray("models") ?: return null
        val names = HashMap<String, String>()
        for (i in 0 until pa.length()) {
            val p = pa.optJSONObject(i) ?: continue
            // P2-C: a JSON null id/name must not become the text "null".
            val pid0 = if (p.isNull("id")) "" else p.optString("id")
            val pname = if (p.isNull("name")) "" else p.optString("name")
            names[pid0] = pname.ifBlank { pid0 }
        }
        val out = ArrayList<Entry>()
        for (i in 0 until ma.length()) {
            val m = ma.optJSONObject(i) ?: continue
            if (!m.optBoolean("enabled", true)) continue
            val mod = if (m.isNull("modality")) "text" else m.optString("modality", "text")  // batch-4 (item 42)
            // P2-37: the modality match is case-insensitive — "TEXT" used to
            // drop the row.
            if (mod.isNotBlank() && !mod.equals("text", ignoreCase = true)) continue
            val pid = if (m.isNull("platform")) "" else m.optString("platform")  // batch-4 (item 42)
            if (pid.isBlank()) continue
            // P2-37: blank-modelId rows are dropped at parse.
            // P2-C#42: a JSON null modelId reached optString as the literal
            // "null" and passed the blank check — "null" entries entered the
            // catalog.
            if (m.isNull("modelId") || m.optString("modelId").isBlank()) continue
            out.add(Entry(pid, names[pid] ?: pid, m.optString("modelId"),
                if (m.isNull("contextWindow")) 0L else m.optLong("contextWindow"),
                m.optBoolean("supportsVision", false), m.optBoolean("supportsTools", false)))
        }
        if (out.isEmpty()) return null
        val c = j.optJSONObject("counts")
        return Catalog(if (j.isNull("version")) "" else j.optString("version"),
            System.currentTimeMillis(),
            pa.length(), c?.optInt("models", out.size) ?: out.size, out)
    }

    /** P2-2: how many characters of history a model with this context window
     *  may carry. Keeps ~75% of the window for history, reserving the rest for
     *  the reply; ~3 characters per token (conservative for Bangla, which
     *  spends more tokens per character than English). Windows under 4k tokens
     *  are treated as unknown. */
    fun historyChars(contextWindowTokens: Long): Long {
        // P2-C: an absurd feed value must not overflow the token math into a
        // negative or runaway budget — clamp to a sane ceiling first.
        val tokens = contextWindowTokens.coerceIn(0L, 10_000_000L)
        if (tokens < 4096) return 32_000L
        val budgetTokens = tokens * 3 / 4
        return budgetTokens.coerceAtLeast(2_000L) * 3
    }
}
