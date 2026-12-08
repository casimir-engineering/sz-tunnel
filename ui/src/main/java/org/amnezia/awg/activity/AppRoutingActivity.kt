/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.activity

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.amnezia.awg.Application
import org.amnezia.awg.R
import org.amnezia.awg.backend.GoBackend
import org.amnezia.awg.model.AppRoutingStore

/**
 * Which apps use the tunnel, the local network, and blocking (with no tunnel connected, and per app while one is).
 * Applies to every tunnel.
 */
class AppRoutingActivity : AppCompatActivity() {
    private val store get() = Application.getAppRouting()
    private var appliedSignature = ""
    private var openingPicker = false

    private lateinit var modeGroup: MaterialButtonToggleGroup
    private lateinit var modeHelp: TextView
    private lateinit var listTitle: TextView
    private lateinit var listSummary: TextView
    private lateinit var blockSwitch: MaterialSwitch
    private lateinit var blockHelp: TextView
    private lateinit var blockRow: View
    private lateinit var blockSummary: TextView
    private lateinit var offlineSwitch: MaterialSwitch
    private lateinit var offlineGroup: MaterialButtonToggleGroup
    private lateinit var offlineRow: View
    private lateinit var offlineSummary: TextView
    private lateinit var sitesModeGroup: MaterialButtonToggleGroup
    private lateinit var sitesTitle: TextView
    private lateinit var sitesSummary: TextView

    /** Turning on blocking without a tunnel needs the VPN permission; a refusal turns the switch back off. */
    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        openingPicker = false
        if (GoBackend.VpnService.prepare(this) != null) offlineSwitch.isChecked = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.app_routing_activity)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        modeGroup = findViewById(R.id.mode_group)
        modeHelp = findViewById(R.id.mode_help)
        listTitle = findViewById(R.id.list_title)
        listSummary = findViewById(R.id.list_summary)
        blockSwitch = findViewById(R.id.block_switch)
        blockHelp = findViewById(R.id.block_help)
        blockRow = findViewById(R.id.block_row)
        blockSummary = findViewById(R.id.block_summary)
        offlineSwitch = findViewById(R.id.offline_switch)
        offlineGroup = findViewById(R.id.offline_group)
        offlineRow = findViewById(R.id.offline_row)
        offlineSummary = findViewById(R.id.offline_summary)
        sitesModeGroup = findViewById(R.id.sites_mode_group)
        sitesTitle = findViewById(R.id.sites_title)
        sitesSummary = findViewById(R.id.sites_summary)

        appliedSignature = savedInstanceState?.getString(KEY_SIGNATURE) ?: signature()

        modeGroup.check(if (store.onlyChosen) R.id.mode_only else R.id.mode_except)
        modeGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            store.onlyChosen = id == R.id.mode_only
            refresh()
        }

        sitesModeGroup.check(if (store.sitesOnlyChosen) R.id.sites_mode_only else R.id.sites_mode_except)
        sitesModeGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            store.sitesOnlyChosen = id == R.id.sites_mode_only
            refresh()
        }
        findViewById<View>(R.id.sites_row).setOnClickListener {
            openingPicker = true
            startActivity(Intent(this, SitesActivity::class.java)
                .putExtra(SitesActivity.EXTRA_LIST, store.currentSitesKey)
                .putExtra(SitesActivity.EXTRA_TITLE, sitesTitle.text.toString()))
        }

        val canBlock = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        blockSwitch.isChecked = store.blockEnabled && canBlock
        blockSwitch.isEnabled = canBlock
        if (!canBlock) blockHelp.setText(R.string.block_needs_android10)
        blockSwitch.setOnCheckedChangeListener { _, checked ->
            store.blockEnabled = checked
            refresh()
        }

        offlineSwitch.isChecked = store.blockWhenDisconnected
        offlineSwitch.setOnCheckedChangeListener { _, checked ->
            store.blockWhenDisconnected = checked
            if (checked) GoBackend.VpnService.prepare(this)?.let {
                openingPicker = true
                vpnPermission.launch(it)
            }
            refresh()
        }
        offlineGroup.check(if (store.blockAllWhenDisconnected) R.id.offline_all else R.id.offline_chosen)
        offlineGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            store.blockAllWhenDisconnected = id == R.id.offline_all
            refresh()
        }

        findViewById<MaterialSwitch>(R.id.local_switch).apply {
            isChecked = store.allowLocalNetwork
            setOnCheckedChangeListener { _, checked -> store.allowLocalNetwork = checked }
        }

        findViewById<View>(R.id.list_row).setOnClickListener {
            openPicker(store.currentListKey, listTitle.text.toString())
        }
        blockRow.setOnClickListener { openPicker(AppRoutingStore.LIST_BLOCKED, getString(R.string.block_picker_title)) }
        offlineRow.setOnClickListener {
            openPicker(AppRoutingStore.LIST_BLOCKED_DISCONNECTED, getString(R.string.offline_picker_title))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SIGNATURE, appliedSignature)
    }

    override fun onStart() {
        super.onStart()
        openingPicker = false
        refresh()
    }

    override fun onStop() {
        super.onStop()
        if (openingPicker || isChangingConfigurations) return
        val now = signature()
        if (now != appliedSignature) {
            appliedSignature = now
            Application.get().restartActiveTunnels()
        }
        // Without a tunnel, brings blocking up, changes it or ends it; does nothing when nothing changed.
        Application.get().refreshBlocking()
    }

    private fun openPicker(list: String, title: String) {
        openingPicker = true
        startActivity(Intent(this, AppPickerActivity::class.java)
            .putExtra(AppPickerActivity.EXTRA_LIST, list)
            .putExtra(AppPickerActivity.EXTRA_TITLE, title))
    }

    /** What the tunnel actually uses: changes elsewhere (a list that is not in use) need no reconnect. */
    private fun signature(): String =
        "${store.onlyChosen}|${store.chosenApps().sorted()}|${store.blockedApps().sorted()}|${store.allowLocalNetwork}|" +
            "${store.sitesOnlyChosen}|${store.list(store.currentSitesKey).sorted()}"

    private fun refresh() {
        val only = store.onlyChosen
        modeHelp.setText(if (only) R.string.routing_mode_only_help else R.string.routing_mode_except_help)
        listTitle.setText(if (only) R.string.routing_list_only else R.string.routing_list_except)
        blockRow.visibility = if (blockSwitch.isChecked) View.VISIBLE else View.GONE
        val offline = offlineSwitch.isChecked
        offlineGroup.visibility = if (offline) View.VISIBLE else View.GONE
        offlineRow.visibility = if (offline && !store.blockAllWhenDisconnected) View.VISIBLE else View.GONE
        val sitesOnly = store.sitesOnlyChosen
        findViewById<TextView>(R.id.sites_mode_help)
            .setText(if (sitesOnly) R.string.sites_mode_only_help else R.string.sites_mode_except_help)
        sitesTitle.setText(if (sitesOnly) R.string.sites_list_only else R.string.sites_list_except)
        sitesSummary.text = summarizeSites(store.list(store.currentSitesKey))
        findViewById<TextView>(R.id.sites_private_dns).apply {
            val name = strictPrivateDns()
            visibility = if (name != null) View.VISIBLE else View.GONE
            if (name != null) text = getString(R.string.sites_private_dns, name)
        }
        findViewById<TextView>(R.id.offline_help).setText(
            if (offline && !store.blockAllWhenDisconnected) R.string.offline_help_chosen else R.string.offline_help)
        lifecycleScope.launch {
            val chosen = withContext(Dispatchers.IO) { summarize(store.list(store.currentListKey)) }
            val blocked = withContext(Dispatchers.IO) { summarize(store.list(AppRoutingStore.LIST_BLOCKED)) }
            val offlineBlocked = withContext(Dispatchers.IO) {
                summarize(store.list(AppRoutingStore.LIST_BLOCKED_DISCONNECTED))
            }
            listSummary.text = chosen
            blockSummary.text = blocked
            offlineSummary.text = offlineBlocked
        }
    }

    /** "3 sites · Chinese sites, example.com, example.org" */
    private fun summarizeSites(sites: Set<String>): String {
        if (sites.isEmpty()) return getString(R.string.sites_list_empty)
        val labels = SitesActivity.sorted(sites)
            .map { if (it == AppRoutingStore.CHINA) getString(R.string.sites_china) else java.net.IDN.toUnicode(it) }
        val count = resources.getQuantityString(R.plurals.sites_count, labels.size, labels.size)
        return "$count · ${labels.take(6).joinToString(", ")}${if (labels.size > 6) "…" else ""}"
    }

    /** The Private DNS provider set in Android settings, if any: lookups then go encrypted and can't be followed. */
    private fun strictPrivateDns(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        for (network in cm.allNetworks) {
            val name = cm.getLinkProperties(network)?.privateDnsServerName
            if (!name.isNullOrEmpty()) return name
        }
        return null
    }

    /** "3 apps · WeChat, Alipay, Taobao", counting only apps that are installed. */
    private fun summarize(packages: Set<String>): String {
        val pm = packageManager
        val labels = packages.mapNotNull { pkg ->
            try {
                pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
        }.sortedWith(String.CASE_INSENSITIVE_ORDER)
        if (labels.isEmpty()) return getString(R.string.routing_list_empty)
        val count = resources.getQuantityString(R.plurals.routing_app_count, labels.size, labels.size)
        return "$count · ${labels.take(6).joinToString(", ")}${if (labels.size > 6) "…" else ""}"
    }

    companion object {
        private const val KEY_SIGNATURE = "applied_signature"
    }
}
