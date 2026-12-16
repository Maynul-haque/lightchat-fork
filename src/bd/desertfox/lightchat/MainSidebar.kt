package bd.desertfox.lightchat

import android.app.Activity
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import org.json.JSONArray
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toolbar
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
/* Item 8: MainActivity split — sidebar. Pure structure move, no behaviour
 * change: these are the same method bodies as extension functions on
 * MainActivity so every private member stays reachable via `internal`. */

internal fun MainActivity.sideButton(label: String): Button {
    val b = Button(this)
    b.text = label
    b.textSize = 15f
    b.setTextColor(Ui.TEXT)
    b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
    b.background = null
    b.isAllCaps = false
    b.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12))
    return b
}

internal fun MainActivity.bottomButtonLp(): LinearLayout.LayoutParams {
    val lp = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    lp.setMargins(0, 0, 0, 0)
    return lp
}

// ---- chat rendering ----

internal fun MainActivity.chatMenu(c: Conversation) {
    // v1.2.10 item 2: pin/unpin and export join the chat menu.
    val items = arrayOf("Rename", "Move to folder…",
        if (c.pinned) "Unpin" else "Pin", "Export chat…", "Delete")
    Dialogs.beautify(android.app.AlertDialog.Builder(this)
        .setTitle(c.title.ifBlank { "(untitled)" })
        .setItems(items) { _, which ->
        when (which) {
            0 -> Dialogs.input(this, "Rename chat", c.title) { t ->
                if (t.isNotEmpty()) { c.title = t; Store.save(); refreshSidebar() }
            }
            1 -> moveChatToFolder(c)
            2 -> {
                c.pinned = !c.pinned
                Store.save()
                refreshSidebar()
                Ui.toast(this, if (c.pinned) "Pinned" else "Unpinned")
            }
            3 -> exportMenu(c)
            else -> Dialogs.confirm(this, "Delete chat", "Delete \"" + c.title.ifBlank { "(untitled)" } + "\"?", "Delete") {
                // P0-6: deleting the chat that is streaming stops the stream
                // first — a stream writing into a deleted conversation left
                // the single-stream guard stuck (see doneStream/failStream).
                if (conv === c && isStreaming()) stopStream()
                for (mm in c.messages) Attachments.deleteAtts(mm.atts)
                Store.chats.remove(c)
                if (conv === c) conv = null
                Store.save()
                renderChat()
                refreshSidebar()
            }
        }
        }.setNegativeButton("Cancel", null).show())
}

/** v1.2.10 item 2: pick the export format for a whole chat. */
internal fun MainActivity.moveChatToFolder(c: Conversation) {
    val names = ArrayList<String>()
    val ids = ArrayList<String>()
    if (c.folderId.isNotEmpty()) {
        names.add("Remove from folder")
        ids.add("")
    }
    for (f in Store.folders) {
        if (f.id == c.folderId) continue
        names.add(f.name)
        ids.add(f.id)
    }
    if (names.isEmpty()) {
        Ui.toast(this, "No folders yet — create one first")
        return
    }
    Dialogs.beautify(android.app.AlertDialog.Builder(this)
        .setTitle("Move \"" + c.title.ifBlank { "(untitled)" } + "\" to…")
        .setItems(names.toTypedArray()) { _, w ->
            c.folderId = ids[w]
            Store.save()
            refreshSidebar()
        }
        .setNegativeButton("Cancel", null).show())
}

internal fun MainActivity.toggleFolder(folderId: String) {
    if (!collapsedFolders.add(folderId)) collapsedFolders.remove(folderId)
    refreshSidebar()
}

internal fun MainActivity.newFolder() {
    Dialogs.input(this, "New folder", "") { t ->
        if (t.isEmpty()) return@input
        Store.folders.add(Folder(java.util.UUID.randomUUID().toString(), t))
        Store.save()
        refreshSidebar()
    }
}

internal fun MainActivity.folderMenu(f: Folder) {
    val items = arrayOf("New chat here", "Rename folder", "Delete folder")
    Dialogs.beautify(android.app.AlertDialog.Builder(this)
        .setTitle(f.name)
        .setItems(items) { _, which ->
            when (which) {
                0 -> newChatInFolder(f.id)
                1 -> Dialogs.input(this, "Rename folder", f.name) { t ->
                    if (t.isNotEmpty()) { f.name = t; Store.save(); refreshSidebar() }
                }
                2 -> Dialogs.confirm(this, "Delete folder",
                    "Delete \"" + f.name + "\"? Its chats are kept — they move back to the unfiled list.",
                    "Delete") {
                    for (c in Store.chats) if (c.folderId == f.id) c.folderId = ""
                    Store.folders.remove(f)
                    collapsedFolders.remove(f.id)
                    // P2 part2 #26: a pending new-chat folder that was
                    // just deleted must not file the next chat under a
                    // nonexistent folder (invisible in the sidebar).
                    if (pendingFolderId == f.id) pendingFolderId = ""
                    Store.save()
                    refreshSidebar()
                }
            }
        }
        .setNegativeButton("Cancel", null).show())
}

internal fun MainActivity.refreshSidebar() {
    val adapter = chatsList.adapter as? ChatsAdapter ?: return
    // v1.3.12 icon task (sidebar step 6): DiffUtil submit — only changed
    // rows rebind, the full-list refresh is gone.
    adapter.submitList(computeSidebarRows())
}

/** v1.3.12 icon task (sidebar step 2): snapshot for a chat row — last
 *  message preview, model name, short date, and whether it is the open
 *  chat, all captured so DiffUtil can see what moved. */
// P2 UI: one precompiled pattern; the preview shows a couple of lines, so
// the collapse runs on a 240-char head of the message instead of the whole
// (multi-KB) last message on the UI thread, for every chat, every refresh.
private val PREVIEW_WS = Regex("\\s+")

internal fun MainActivity.sidebarChatRow(c: Conversation): SidebarRow.Chat {
    return SidebarRow.Chat(c, "", Router.displayModel(c.modelId), shortDate(c.updatedAt), conv === c)
}

/** "MMM d" — the same date format the old sidebar row used. */
internal fun MainActivity.shortDate(ts: Long): String =
    java.text.SimpleDateFormat("MMM d", java.util.Locale.US).format(java.util.Date(ts))

/** Sidebar rows for the current search query: a flat filtered list
 *  while searching; otherwise folder sections on top, then unfiled
 *  chats grouped under date headers. Store.chats is newest-first, so
 *  groups come out in order. */
internal fun MainActivity.computeSidebarRows(): List<SidebarRow> {
    val q = sidebarQuery.trim().lowercase()
    val rows = ArrayList<SidebarRow>()
    if (q.isNotEmpty()) {
        val hits = Store.chats.filter { it.title.lowercase().contains(q) }
        rows.add(SidebarRow.Header("Search results (" + hits.size + ")"))
        for (c in hits) rows.add(sidebarChatRow(c))
        return rows
    }
    // v1.2.10 item 2: pinned chats hold a section at the very top and
    // leave their normal folder/unfiled position.
    val pinned = Store.chats.filter { it.pinned }
    if (pinned.isNotEmpty()) {
        rows.add(SidebarRow.Header("Pinned (" + pinned.size + ")"))
        for (c in pinned) rows.add(sidebarChatRow(c))
    }
    for (f in Store.folders) {
        val inFolder = Store.chats.filter { it.folderId == f.id && !it.pinned }
        val expanded = !collapsedFolders.contains(f.id)
        rows.add(SidebarRow.FolderHead(f, expanded, inFolder.size))
        if (expanded) for (c in inFolder) rows.add(sidebarChatRow(c))
    }
    var lastLabel: String? = null
    val folderIds = Store.folders.map { it.id }.toHashSet()
    for (c in Store.chats) {
        // P2 part2 #26: a chat filed under a folder that no longer
        // exists shows as unfiled instead of vanishing from both lists.
        if ((c.folderId.isNotEmpty() && c.folderId in folderIds) || c.pinned) continue
        val label = dateGroupLabel(c.updatedAt)
        if (label != lastLabel) {
            rows.add(SidebarRow.Header(label))
            lastLabel = label
        }
        rows.add(sidebarChatRow(c))
    }
    return rows
}

internal fun MainActivity.dateGroupLabel(ts: Long): String {
    val cal = java.util.Calendar.getInstance()
    cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
    cal.set(java.util.Calendar.MINUTE, 0)
    cal.set(java.util.Calendar.SECOND, 0)
    cal.set(java.util.Calendar.MILLISECOND, 0)
    val dayMs = 24L * 60 * 60 * 1000
    val todayStart = cal.timeInMillis
    return when {
        ts >= todayStart -> "Today"
        ts >= todayStart - dayMs -> "Yesterday"
        ts >= todayStart - 7 * dayMs -> "Previous 7 days"
        ts >= todayStart - 30 * dayMs -> "Previous 30 days"
        else -> "Older"
    }
}

// ---- sidebar ----

internal fun MainActivity.openSidebar() {
    // P2 part2 #23: send/edit/regen/delete reorder via Store.touch but
    // never refreshed the drawer — refresh on open so order/date/
    // highlight are never stale.
    refreshSidebar()
    // v1.2.2: opening the sidebar hides the keyboard.
    val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
    currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    scrim.visibility = View.VISIBLE
    scrim.alpha = 0f
    scrim.animate().alpha(1f).setDuration(180).start()
    sidebarPanel.animate().translationX(0f).setDuration(200).start()
}

internal fun MainActivity.closeSidebar() {
    scrim.animate().alpha(0f).setDuration(180).withEndAction { scrim.visibility = View.GONE }.start()
    // P2 part2 #27: re-read the width when the animation ENDS — a
    // rotation/resize during the 200 ms close widened the panel past
    // the captured offset and left a strip visible with no scrim.
    sidebarPanel.animate().translationX(-sidebarPanel.width.toFloat()).setDuration(200)
        .withEndAction { sidebarPanel.translationX = -sidebarPanel.width.toFloat() }
        .start()
}

internal fun MainActivity.hideKeyboard() {
    try {
        val im = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager
        im.hideSoftInputFromWindow(input.windowToken, 0)
    } catch (e: Exception) {}
}

// ---- attachments ----

