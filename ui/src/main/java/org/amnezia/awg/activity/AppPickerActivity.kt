/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.activity

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.model.AppRoutingStore
import java.util.Locale

/** Choose installed apps for one list. Every change is saved at once. */
class AppPickerActivity : AppCompatActivity() {
    private class App(val packageName: String, val label: String, val icon: Drawable, val system: Boolean) {
        val chineseName = hasHan(label)
        val searchText = "${label.lowercase(Locale.ROOT)} ${packageName.lowercase(Locale.ROOT)}"
    }

    private val store get() = Application.getAppRouting()
    private lateinit var listKey: String
    private val selected = LinkedHashSet<String>()
    private var allApps = emptyList<App>()
    private var shown = emptyList<App>()
    private var query = ""
    private var showSystem = false

    private lateinit var toolbar: MaterialToolbar
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.app_picker_activity)
        listKey = intent.getStringExtra(EXTRA_LIST) ?: AppRoutingStore.LIST_EXCEPT
        selected += store.list(listKey)

        toolbar = findViewById(R.id.toolbar)
        toolbar.title = intent.getStringExtra(EXTRA_TITLE)
        toolbar.setNavigationOnClickListener { finish() }
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        findViewById<TextInputEditText>(R.id.search).doAfterTextChanged {
            query = it?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
            applyFilter()
        }
        findViewById<Chip>(R.id.chip_chinese).setOnClickListener {
            selectMany(allApps.filter { it.chineseName && (showSystem || !it.system) }.map { it.packageName })
        }
        findViewById<Chip>(R.id.chip_suggested).apply {
            visibility = if (listKey == AppRoutingStore.LIST_EXCEPT) View.VISIBLE else View.GONE
            setOnClickListener {
                lifecycleScope.launch {
                    selectMany(withContext(Dispatchers.IO) { store.installedSuggestions() }.toList())
                }
            }
        }
        findViewById<Chip>(R.id.chip_system).setOnCheckedChangeListener { _, checked ->
            showSystem = checked
            applyFilter()
        }
        findViewById<Chip>(R.id.chip_clear).setOnClickListener {
            val before = selected.toSet()
            if (before.isEmpty()) return@setOnClickListener
            selected.clear()
            changed()
            Snackbar.make(list, resources.getQuantityString(R.plurals.picker_removed, before.size, before.size), Snackbar.LENGTH_LONG)
                .setAction(R.string.picker_undo) { selected += before; changed() }
                .show()
        }

        updateTitle()
        load()
    }

    private fun load() {
        val progress = findViewById<CircularProgressIndicator>(R.id.progress)
        lifecycleScope.launch {
            allApps = withContext(Dispatchers.IO) { installedApps() }
            progress.visibility = View.GONE
            applyFilter()
        }
    }

    /** Apps that can use the internet, chosen ones first, then by name. */
    private fun installedApps(): List<App> {
        val pm = packageManager
        val launchable = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName }.toSet()
        val initiallySelected = selected.toSet()
        return pm.getPackagesHoldingPermissions(arrayOf(Manifest.permission.INTERNET), 0)
            .asSequence()
            .filter { it.packageName != packageName }
            .mapNotNull { info ->
                val ai: ApplicationInfo = info.applicationInfo ?: return@mapNotNull null
                // Apps without a home-screen icon are system parts and background services.
                App(info.packageName, ai.loadLabel(pm).toString(), ai.loadIcon(pm), info.packageName !in launchable)
            }
            .sortedWith(compareBy<App> { it.packageName !in initiallySelected }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.label })
            .toList()
    }

    private fun applyFilter() {
        shown = allApps.filter {
            (showSystem || !it.system || it.packageName in selected) && (query.isEmpty() || it.searchText.contains(query))
        }
        adapter.notifyDataSetChanged()
        empty.visibility = if (shown.isEmpty() && allApps.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun selectMany(packages: Collection<String>) {
        val added = packages.filter { it !in selected }
        if (added.isEmpty()) return
        selected += added
        changed()
        Snackbar.make(list, resources.getQuantityString(R.plurals.picker_added, added.size, added.size), Snackbar.LENGTH_LONG)
            .setAction(R.string.picker_undo) { selected -= added.toSet(); changed() }
            .show()
    }

    private fun changed() {
        store.setList(listKey, selected)
        updateTitle()
        adapter.notifyDataSetChanged()
    }

    private fun updateTitle() {
        toolbar.subtitle = resources.getQuantityString(R.plurals.picker_selected_count, selected.size, selected.size)
    }

    private inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.icon)
        val label: TextView = view.findViewById(R.id.label)
        val pkg: TextView = view.findViewById(R.id.package_name)
        val check: MaterialCheckBox = view.findViewById(R.id.check)
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.app_picker_item, parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val app = shown[position]
            holder.icon.setImageDrawable(app.icon)
            holder.label.text = app.label
            holder.pkg.text = app.packageName
            holder.check.isChecked = app.packageName in selected
            holder.itemView.setOnClickListener {
                if (!selected.remove(app.packageName)) selected += app.packageName
                store.setList(listKey, selected)
                updateTitle()
                notifyItemChanged(holder.adapterPosition)
            }
        }
    }

    companion object {
        private fun hasHan(text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) return true
                i += Character.charCount(cp)
            }
            return false
        }

        const val EXTRA_LIST = "list"
        const val EXTRA_TITLE = "title"
    }
}
