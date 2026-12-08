/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.activity

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.model.AppRoutingStore
import java.net.IDN
import java.util.Locale

/** The sites that connect directly, or the sites that use the tunnel: add a name, remove one, or add Chinese sites. */
class SitesActivity : AppCompatActivity() {
    private val store get() = Application.getAppRouting()
    private lateinit var listKey: String
    private lateinit var toolbar: MaterialToolbar
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var chinese: Chip
    private lateinit var field: TextInputEditText
    private lateinit var fieldLayout: TextInputLayout
    private var sites = mutableListOf<String>()
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.sites_activity)
        listKey = intent.getStringExtra(EXTRA_LIST) ?: AppRoutingStore.LIST_SITES_EXCEPT
        toolbar = findViewById(R.id.toolbar)
        toolbar.title = intent.getStringExtra(EXTRA_TITLE)
        toolbar.setNavigationOnClickListener { finish() }
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        chinese = findViewById(R.id.chip_chinese)
        field = findViewById(R.id.add_field)
        fieldLayout = findViewById(R.id.add_layout)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        sites = sorted(store.list(listKey))

        findViewById<View>(R.id.add_button).setOnClickListener { addTyped() }
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) addTyped()
            action == EditorInfo.IME_ACTION_DONE
        }
        field.doAfterTextChanged { fieldLayout.error = null }
        chinese.setOnClickListener {
            add(AppRoutingStore.CHINA)
            Snackbar.make(list, getString(R.string.sites_added, getString(R.string.sites_china)), Snackbar.LENGTH_LONG)
                .setAction(R.string.picker_undo) { sites = sorted(sites - AppRoutingStore.CHINA); changed() }
                .show()
        }
        changed(save = false)
    }

    private fun addTyped() {
        val typed = field.text?.toString() ?: ""
        if (typed.isBlank()) return
        val name = cleanName(typed)
        if (name == null) {
            fieldLayout.error = getString(R.string.sites_add_invalid)
            return
        }
        field.setText("")
        add(name)
        list.scrollToPosition(sites.indexOf(name))
    }

    private fun add(site: String) {
        if (site in sites) return
        sites = sorted(sites + site)
        changed()
    }

    private fun remove(site: String) {
        sites = sorted(sites - site)
        changed()
        val label = if (site == AppRoutingStore.CHINA) getString(R.string.sites_china) else site
        Snackbar.make(list, getString(R.string.sites_removed, label), Snackbar.LENGTH_LONG)
            .setAction(R.string.picker_undo) { add(site) }
            .show()
    }

    private fun changed(save: Boolean = true) {
        if (save) store.setList(listKey, sites.toSet())
        val count = sites.size
        toolbar.subtitle = resources.getQuantityString(R.plurals.sites_count, count, count)
        chinese.visibility =
            if (listKey == AppRoutingStore.LIST_SITES_EXCEPT && AppRoutingStore.CHINA !in sites) View.VISIBLE else View.GONE
        empty.setText(if (listKey == AppRoutingStore.LIST_SITES_ONLY) R.string.sites_empty_only else R.string.sites_empty_except)
        empty.visibility = if (sites.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val label: TextView = view.findViewById(R.id.label)
        val detail: TextView = view.findViewById(R.id.detail)
        val remove: ImageButton = view.findViewById(R.id.remove)
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = sites.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.sites_item, parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val site = sites[position]
            val china = site == AppRoutingStore.CHINA
            holder.label.text = if (china) getString(R.string.sites_china) else IDN.toUnicode(site)
            holder.detail.visibility = if (china) View.VISIBLE else View.GONE
            if (china) holder.detail.setText(R.string.sites_china_detail)
            holder.remove.contentDescription = getString(R.string.sites_remove, holder.label.text)
            holder.remove.setOnClickListener { remove(site) }
        }
    }

    companion object {
        const val EXTRA_LIST = "list"
        const val EXTRA_TITLE = "title"

        /** Chinese sites first, then names in order. */
        fun sorted(sites: Collection<String>): MutableList<String> =
            sites.sortedWith(compareBy<String> { it != AppRoutingStore.CHINA }.thenBy { it }).toMutableList()

        /** "https://www.Example.com/page" becomes "example.com"; null when it isn't a site name. */
        fun cleanName(typed: String): String? {
            var s = typed.trim().lowercase(Locale.ROOT)
            s = s.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            s = s.substringAfterLast('@').substringBefore(':').trim('.')
            if (s.startsWith("*.")) s = s.substring(2)
            if (s.startsWith("www.") && s.count { it == '.' } >= 2) s = s.substring(4)
            s = try {
                IDN.toASCII(s, IDN.ALLOW_UNASSIGNED)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (s.isEmpty() || s.length > 253) return null
            val label = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")
            if (!s.split('.').all { label.matches(it) }) return null
            return s
        }
    }
}
