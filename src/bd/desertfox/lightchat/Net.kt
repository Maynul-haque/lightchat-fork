package bd.desertfox.lightchat

/** P1-13: one shared capped body reader for every HTTP response the app
 *  pulls into memory (search fetch, read_link, catalog sync — the same
 *  helper the remaining capped-read items reuse). The old pattern read the
 *  whole body (bytes()/string()) and only THEN checked the size, so a
 *  hostile or huge body OOMed before the cap could apply. This reads in
 *  chunks and never materialises more than the cap. */
object Net {
    /** Read the response body as a String, never more than [capBytes] bytes
     *  in memory. truncateToEnd=false: a body larger than the cap returns
     *  null (the caller treats it as a failed fetch, like the old over-cap
     *  nulls). truncateToEnd=true: reading stops at the cap and what was
     *  read is returned (the caller's post-read truncation, now bounded).
     *  The count is decoded bytes, so gzip bodies are capped after
     *  decompression. Returns null only for an absent body, or an over-cap
     *  body when not truncating. */
    fun cappedString(resp: okhttp3.Response, capBytes: Int, truncateToEnd: Boolean = false): String? {
        val src = resp.body ?: return null
        val buf = java.io.ByteArrayOutputStream(if (capBytes < 64 * 1024) capBytes else 64 * 1024)
        src.byteStream().use { ins ->
            val chunk = ByteArray(16 * 1024)
            while (true) {
                val n = try { ins.read(chunk) } catch (e: Exception) { return null }
                if (n < 0) break
                if (buf.size() + n > capBytes) {
                    if (!truncateToEnd) return null
                    buf.write(chunk, 0, capBytes - buf.size())
                    break
                }
                buf.write(chunk, 0, n)
            }
        }
        return buf.toString("UTF-8")
    }

    /** P1-24: the same capped read for an already-open InputStream (an intent
     *  file import), so a selected file cannot OOM the reader; null over cap. */
    fun cappedStream(input: java.io.InputStream, capBytes: Int,
                     truncateToEnd: Boolean = false): String? =
        cappedBytes(input, capBytes, truncateToEnd)?.toString(Charsets.UTF_8)

    /** P1-29: capped streaming read for binary bodies — reads in 16 KB
     *  chunks, aborts past the cap without materialising the whole body,
     *  and returns null over cap unless truncation is asked for. */
    fun cappedBytes(input: java.io.InputStream, capBytes: Int,
                    truncateToEnd: Boolean = false): ByteArray? {
        // P2-C#43: the close is now a finally — a read exception mid-stream
        // used to leak the socket. The bounded drain (P2-C) is unchanged.
        try {
            val out = java.io.ByteArrayOutputStream(8192)
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > capBytes) {
                    if (!truncateToEnd) return null
                    out.write(buf, 0, capBytes - out.size())
                    var drained = 0L
                    while (drained < 32L * 1024 * 1024) {
                        val d = input.read(buf)
                        if (d < 0) break
                        drained += d
                    }
                    return out.toByteArray()
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally { try { input.close() } catch (e: Exception) {} }
    }

    // P1-79 (Muse residual): fetch_url's live HTTP calls are tracked here so
    // a timed-out tool call cancels the orphaned fetch instead of leaving it
    // reading in the background. Tracked per call — no single-slot overwrite.
    private val fetches = HashSet<okhttp3.Call>()
    fun trackFetch(c: okhttp3.Call) = synchronized(fetches) { fetches.add(c) }
    fun untrackFetch(c: okhttp3.Call) = synchronized(fetches) { fetches.remove(c) }
    fun cancelFetches() = synchronized(fetches) {
        for (c in fetches) try { c.cancel() } catch (_: Exception) {}
        fetches.clear()
    }
}
