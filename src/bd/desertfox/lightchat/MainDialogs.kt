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
/* Item 8: MainActivity split — dialogs. Pure structure move, no behaviour
 * change: these are the same method bodies as extension functions on
 * MainActivity so every private member stays reachable via `internal`. */

internal fun MainActivity.templatesDialog() {
    val ts = Store.settings.promptTemplates
    val items = ArrayList(ts)
    items.add("Edit template list")
    Dialogs.beautify(android.app.AlertDialog.Builder(this)
        .setTitle("Prompt templates")
        .setItems(items.toTypedArray()) { d, w ->
            d.dismiss()
            if (w >= ts.size) editTemplatesDialog() else insertTemplate(ts[w])
        }.show())
}

internal fun MainActivity.insertTemplate(t: String) {
    val ed = input.text
    val at = input.selectionEnd.coerceIn(0, ed.length)
    ed.insert(at, t)
    input.setSelection(Math.min(ed.length, at + t.length))
}

/** Editable list: one template per --- separated block. */
internal fun MainActivity.editTemplatesDialog() {
    val box = android.widget.EditText(this)
    box.setText(Store.settings.promptTemplates.joinToString("\n---\n"))
    box.minLines = 6
    // P1-41: the template editor's text was default-styled for the dark base
    // theme — invisible on the light surface.
    box.setTextColor(Ui.TEXT)
    box.setHintTextColor(Ui.DIM)
    Dialogs.beautify(android.app.AlertDialog.Builder(this)
        .setTitle("Edit templates (separate with --- lines)")
        .setView(box)
        .setPositiveButton("Save") { _, _ ->
            val parts = box.text.toString().split(Regex("\\n-{3,}\\n"))
            Store.settings.promptTemplates = ArrayList(
                parts.map { it.trim('\n') }.filter { it.isNotBlank() })
            Store.save()
            Ui.toast(this, "Templates saved")
        }
        .setNegativeButton("Cancel", null)
        .show())
}

