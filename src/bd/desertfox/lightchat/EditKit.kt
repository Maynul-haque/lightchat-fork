package bd.desertfox.lightchat

/** Item 11: edit → regenerate. Editing a sent user message drops it and
 *  everything after it from the conversation and puts the text back in the
 *  input box; sending then re-runs the stream from that point. The pure
 *  part lives here so the JVM suite can pin the truncation and the
 *  attachment-keeping behaviour. */
object EditKit {
    /** Remove [m] and everything after it from [messages]; return the
     *  (content, attachments) to re-send, or null when the message is not
     *  in [messages]. */
    fun truncateForEdit(messages: MutableList<Msg>, m: Msg): Pair<String, List<Att>>? {
        val idx = messages.indexOf(m)
        if (idx < 0) return null
        val atts = ArrayList(m.atts)
        while (messages.size > idx) messages.removeAt(idx)
        return m.content to atts
    }

    /** Recheck R1-A item 6 (Dec 16): resolve the provider+model a resend
     *  would use, with the exact error startStream would fail with, WITHOUT
     *  mutating the conversation. Edit/Regenerate/Retry used to truncate
     *  first and only then discover there was no provider/key/model, so
     *  the deleted replies were gone for good. startStream itself uses
     *  this same resolution, so the pre-check can never drift from it.
     *  Returns (provider, model, error); error != null means do not
     *  truncate. Pure apart from reading Store/Router state. */
    fun resolveTarget(c: Conversation): Triple<Provider?, String, String?> {
        var p = Store.effectiveProvider(c)
            ?: return Triple(null, "", "Add a provider first (Providers in the sidebar)")
        var model = if (c.modelId.isNotBlank()) c.modelId else Store.settings.defaultModel
        if (model == Router.COMBO) {
            val chain = Router.comboCandidates()
            if (chain.isEmpty()) return Triple(null, "",
                "Favourite combo is empty or all its models are unavailable \u2014 edit it in Routing")
            p = chain[0].p
            model = chain[0].model
        }
        if (model == Router.AUTO) {
            val picked = Router.pickAuto(p)
                ?: return Triple(null, "",
                    "Auto needs a provider with fetched models \u2014 fetch models in Providers or pick one manually")
            p = picked.first
            model = picked.second
        }
        val localHost = p.baseUrl.contains("127.0.0.1") || p.baseUrl.contains("localhost")
        if (p.apiKey.isBlank() && !localHost) return Triple(null, "",
            "Add your " + p.name + " API key first \u2014 Providers, tap the provider, paste the key")
        if (model.isBlank()) return Triple(null, "",
            "Select a model first (tap the name at the top)")
        return Triple(p, model, null)
    }

    /** Recheck R1-A item 6: a queued (offline, unsent) user message inside
     *  the range a truncate would remove must block the truncate \u2014 it was
     *  never sent, so deleting it silently loses the user's text. The
     *  message being edited itself is excepted: its replacement carries
     *  the queued flag instead. */
    /** P2 part2 #29: attachments of the messages a truncate removes,
     *  excluding [keep]'s own (the edited message re-sends with its
     *  attachments). Edit/Regenerate used to orphan these files on disk
     *  forever — only single-message Delete cleaned up. Pure. */
    fun orphanAtts(messages: List<Msg>, fromIdx: Int, keep: Msg? = null): List<Att> {
        val out = ArrayList<Att>()
        for (i in fromIdx until messages.size) {
            val m = messages[i]
            if (m !== keep) out.addAll(m.atts)
        }
        return out
    }

    /** P2 part2 #29: the derived chat title for a first user turn —
     *  same rule onSend uses, shared so editing the first message
     *  re-derives it instead of leaving the old title. Pure. */
    fun derivedTitle(text: String, firstAttName: String?): String =
        text.trim().take(40).ifBlank { firstAttName?.take(40) ?: "Chat" }

    fun queuedInRange(messages: List<Msg>, fromIdx: Int, except: Msg? = null): Boolean {
        for (i in fromIdx until messages.size) {
            val m = messages[i]
            if (m !== except && m.role == "user" && m.queued) return true
        }
        return false
    }
}
