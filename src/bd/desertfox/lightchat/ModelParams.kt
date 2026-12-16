package bd.desertfox.lightchat

import org.json.JSONObject

/** v1.2.10 wishlist item 3: per-model generation parameters the user sets on
 *  a model (Models tab, long-press): temperature and max_tokens. Empty by
 *  default — P1-4 still holds: a parameter is only SENT when the user set it,
 *  because reasoning models reject a non-default temperature with HTTP 400. */
object ModelParams {
    /** P2-4 (recheck part 3): the SAME 1M bound the LAN path (C12)
     *  enforces — the stored per-model path accepted any positive Int
     *  and sent 2147483647 verbatim. */
    const val MAX_TOKENS_CAP = 1_000_000

    class Params(val temperature: Double?, val maxTokens: Int?) {
        val isEmpty: Boolean get() = temperature == null && maxTokens == null
        fun toJson(): JSONObject {
            val o = JSONObject()
            if (temperature != null) o.put("temperature", temperature)
            if (maxTokens != null) o.put("maxTokens", maxTokens)
            return o
        }
        companion object {
            /** P2-30: same range as the Models dialog (P2-20) — finite, 0..2.
             *  A bad value becomes null (parameter simply not sent). */
            fun sanitize(t: Double?): Double? {
                if (t == null) return null
                if (t.isNaN() || t.isInfinite() || t < 0.0 || t > 2.0) return null
                return t
            }

            fun from(j: JSONObject): Params {
                val raw = if (j.has("temperature")) j.optDouble("temperature") else null
                // P2-30: a NaN/Infinity/out-of-range temperature used to
                // survive load and throw JSONException at send time.
                val t = sanitize(raw)
                if (raw != null && t == null) Store.log("model params: bad temperature dropped")
                val m = if (j.has("maxTokens")) j.optInt("maxTokens").let {
                    if (it > 0) minOf(it, MAX_TOKENS_CAP) else null } else null
                return Params(t, m)
            }
        }
    }

    fun key(providerId: String, model: String): String = providerId + ":" + model

    /** Adds the saved parameters onto a request body; nothing is added when
     *  none are set. The Responses API names the token cap differently. */
    fun apply(body: JSONObject, p: Params?, responses: Boolean,
              skipTemperature: Boolean = false) {
        if (p == null || p.isEmpty) return
        // DeepThink: reasoning models reject a non-default temperature (P1-4)
        // — skip it whenever the toggle is on, even if the user set one.
        p.temperature?.let {
            // P2-30: never throw at send — a bad stored temperature is dropped.
            if (!skipTemperature && Params.sanitize(it) != null) body.put("temperature", it)
        }
        p.maxTokens?.let {
            if (it > 0) body.put(if (responses) "max_output_tokens" else "max_tokens",
                minOf(it, MAX_TOKENS_CAP)) }
    }

    // ---- Muse residual C12: LAN proxy sampling params -------------------
    // /v1/chat/completions and /v1/messages used to DROP the client's
    // temperature / max_tokens / top_p / stop — the proxy built its
    // upstream body without them. Explicit request params now ride through
    // and are applied AFTER the per-model Store params, so a client's
    // explicit ask wins. C12 r2 (Muse, Dec 15): Responses bodies take their
    // own names now — the token cap is mapped to max_output_tokens and the
    // fields Responses does not take are dropped instead of landing raw.

    /** C12 r3 (Muse, Dec 15): validators for the explicit client sampling
     *  params — only a value an OpenAI-compatible upstream can actually
     *  accept rides through; anything else is dropped here instead of
     *  400-ing the real request at the provider. */
    private fun numOk(v: Any?, lo: Double, hi: Double): Boolean {
        if (v !is Number) return false
        val d = v.toDouble()
        return !d.isNaN() && !d.isInfinite() && d >= lo && d <= hi
    }

    /** C12 r4 (owner residue, Dec 16): the token cap is bounded — an
     *  unbounded integral double (max_tokens: 1e20) used to pass
     *  verbatim and 400 at the provider (or worse, be honoured as an
     *  absurd generation budget). 1M is past every current model's
     *  output cap; anything above is a client bug, dropped like any
     *  other invalid value. */
    private fun intOk(v: Any?): Boolean =
        v is Number && !v.toDouble().isInfinite() &&
            v.toDouble() == Math.floor(v.toDouble()) &&
            v.toDouble() > 0 && v.toDouble() <= MAX_TOKENS_CAP

    /** C12 r4: the validated value as an Int — max_tokens: 512.0 used
     *  to ride through as the double 512.0; upstreams that type-check
     *  reject a float token cap. Null when intOk refuses the value. */
    private fun intVal(v: Any?): Int? =
        if (intOk(v)) (v as Number).toInt() else null

    /** C12 r4: a stop is a NON-EMPTY string or a non-empty array of
     *  non-empty strings — stop: "" and stop: [42, null] used to
     *  forward verbatim and 400 at the provider. */
    // P2-4 (recheck part 3): stop was unbounded — any count/length of
    // strings rode through. OpenAI accepts at most 4 sequences; 16 x
    // 256 chars is generous headroom past every real client.
    private fun stopOk(v: Any?): Boolean = when (v) {
        is String -> v.isNotEmpty() && v.length <= 256
        is org.json.JSONArray -> v.length() in 1..16 &&
            (0 until v.length()).all {
                val e = v.opt(it); e is String && e.isNotEmpty() && e.length <= 256 }
        else -> false
    }

    /** Sampling params from an OpenAI-shaped request body, or null when the
     *  client sent none. C12 r3 (Muse, Dec 15): every param is validated
     *  before it rides — an out-of-range temperature/top_p, a non-positive
     *  or non-integer max_tokens, or a non-string stop used to be forwarded
     *  verbatim and 400 at the provider. top_k is NO LONGER forwarded at
     *  all: several OpenAI-compatible upstreams reject it with HTTP 400,
     *  and the proxy cannot know which ones accept it. */
    fun apiParamsFromOpenAI(j: JSONObject): JSONObject? {
        val out = JSONObject()
        if (numOk(j.opt("temperature"), 0.0, 2.0)) out.put("temperature", j.get("temperature"))
        // C12 r4: emit the cap as an integer, never the client's double.
        intVal(j.opt("max_tokens"))?.let { out.put("max_tokens", it) }
        intVal(j.opt("max_completion_tokens"))?.let { out.put("max_completion_tokens", it) }
        if (numOk(j.opt("top_p"), 0.0, 1.0)) out.put("top_p", j.get("top_p"))
        if (stopOk(j.opt("stop"))) out.put("stop", j.get("stop"))
        return if (out.length() == 0) null else out
    }

    /** Sampling params from an Anthropic-shaped request body, or null when
     *  the client sent none. Anthropic's stop_sequences remaps to OpenAI's
     *  stop (a bare "stop" some clients send is carried as-is). C12 r3:
     *  validated like the OpenAI path, and top_k is not forwarded — it
     *  reaches an OpenAI-compatible upstream and can 400 there too. */
    fun apiParamsFromAnthropic(j: JSONObject): JSONObject? {
        val out = JSONObject()
        if (numOk(j.opt("temperature"), 0.0, 2.0)) out.put("temperature", j.get("temperature"))
        intVal(j.opt("max_tokens"))?.let { out.put("max_tokens", it) }
        if (numOk(j.opt("top_p"), 0.0, 1.0)) out.put("top_p", j.get("top_p"))
        // C12 r4: stop_sequences gets the same element validation as
        // stop — [42, null] used to forward unchecked.
        val stops = j.optJSONArray("stop_sequences")
        if (stops != null && stopOk(stops)) out.put("stop", stops)
        if (j.has("stop") && !j.isNull("stop") && stopOk(j.opt("stop"))) out.put("stop", j.get("stop"))
        return if (out.length() == 0) null else out
    }

    /** Copies explicit client sampling params onto an upstream body, after
     *  (and over) the per-model params. */
    fun applyApiParams(body: JSONObject, apiParams: JSONObject?, responses: Boolean = false) {
        if (apiParams == null) return
        // C12 r4 (owner residue, Dec 16): validate HERE too, not only in
        // the from* builders — a hand-built or future param set used to
        // bypass every validator and land verbatim on the upstream
        // body. Same rules, same integer emission; the Responses
        // mapping below is unchanged.
        if (!responses) {
            // C12 r3: top_k never lands on a body — dropped at the from*
            // validators, and dropped again here for any hand-built set.
            if (numOk(apiParams.opt("temperature"), 0.0, 2.0))
                body.put("temperature", apiParams.get("temperature"))
            intVal(apiParams.opt("max_tokens"))?.let { body.put("max_tokens", it) }
            intVal(apiParams.opt("max_completion_tokens"))?.let {
                body.put("max_completion_tokens", it) }
            if (numOk(apiParams.opt("top_p"), 0.0, 1.0))
                body.put("top_p", apiParams.get("top_p"))
            if (apiParams.has("stop") && !apiParams.isNull("stop") &&
                stopOk(apiParams.opt("stop")))
                body.put("stop", apiParams.get("stop"))
            return
        }
        // Muse residual C12 r2 (Dec 15): the call site applies client params
        // to Responses bodies too — a client's max_tokens / stop used to be
        // put on VERBATIM (chat-completions spellings the Responses API
        // ignores or rejects). Map the token cap to its Responses name and
        // drop the fields Responses does not take.
        if (numOk(apiParams.opt("temperature"), 0.0, 2.0))
            body.put("temperature", apiParams.get("temperature"))
        if (numOk(apiParams.opt("top_p"), 0.0, 1.0))
            body.put("top_p", apiParams.get("top_p"))
        val mt = when {
            apiParams.has("max_tokens") && !apiParams.isNull("max_tokens") -> apiParams.opt("max_tokens")
            apiParams.has("max_completion_tokens") && !apiParams.isNull("max_completion_tokens") -> apiParams.opt("max_completion_tokens")
            else -> null
        }
        intVal(mt)?.let { body.put("max_output_tokens", it) }
    }
}
