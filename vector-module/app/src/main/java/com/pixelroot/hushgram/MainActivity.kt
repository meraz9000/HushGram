package com.pixelroot.hushgram

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import app.hushgram.extension.instagram.settings.SettingsEntry
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.pixelroot.hushgram.runtime.HushGramPlan
import io.github.libxposed.service.XposedService

class MainActivity : AppCompatActivity(), App.ServiceStateListener {

    private lateinit var statusTitle: TextView
    private lateinit var statusSubtitle: TextView
    private lateinit var targetInfoText: TextView
    private lateinit var requestScopeButton: MaterialButton
    private lateinit var openSettingsButton: MaterialButton
    private lateinit var openInstagramButton: MaterialButton
    private lateinit var hotReloadButton: MaterialButton

    private lateinit var masterSwitch: MaterialSwitch
    private lateinit var pureBlackSwitch: MaterialSwitch
    private lateinit var adIdSwitch: MaterialSwitch

    private lateinit var patchSummaryText: TextView
    private lateinit var patchListText: TextView

    private var suppressSwitchEvents = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusTitle = findViewById(R.id.statusTitle)
        statusSubtitle = findViewById(R.id.statusSubtitle)
        targetInfoText = findViewById(R.id.targetInfoText)
        requestScopeButton = findViewById(R.id.requestScopeButton)
        openSettingsButton = findViewById(R.id.openSettingsButton)
        openInstagramButton = findViewById(R.id.openInstagramButton)
        hotReloadButton = findViewById(R.id.hotReloadButton)

        masterSwitch = findViewById(R.id.masterSwitch)
        pureBlackSwitch = findViewById(R.id.pureBlackSwitch)
        adIdSwitch = findViewById(R.id.adIdSwitch)

        patchSummaryText = findViewById(R.id.patchSummaryText)
        patchListText = findViewById(R.id.patchListText)

        bindPlanDetails()
        bindConfig(App.loadConfig(this))
        setupListeners()
    }

    override fun onStart() {
        super.onStart()
        App.addServiceStateListener(this, true)
        bindConfig(App.loadConfig(this))
    }

    override fun onStop() {
        App.removeServiceStateListener(this)
        super.onStop()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        runOnUiThread {
            updateVectorStatus(service)
            bindConfig(App.loadConfig(this))
        }
    }

    private fun setupListeners() {
        val onToggle = {
            if (!suppressSwitchEvents) {
                val cfg = HushGramVectorConfig(
                    masterEnabled = masterSwitch.isChecked,
                    pureBlackEnabled = pureBlackSwitch.isChecked,
                    blockAdIdEnabled = adIdSwitch.isChecked,
                )
                val synced = App.persistConfig(this, cfg)
                Toast.makeText(
                    this,
                    if (synced) "Saved — restart Instagram to apply runtime theme/ID changes"
                    else "Saved locally (enable module in Vector Manager)",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        masterSwitch.setOnCheckedChangeListener { _, _ -> onToggle() }
        pureBlackSwitch.setOnCheckedChangeListener { _, _ -> onToggle() }
        adIdSwitch.setOnCheckedChangeListener { _, _ -> onToggle() }

        openSettingsButton.setOnClickListener {
            openHushGramSettingsInInstagram()
        }
        openInstagramButton.setOnClickListener {
            openInstagram()
        }
    }

    private fun bindConfig(cfg: HushGramVectorConfig) {
        suppressSwitchEvents = true
        try {
            masterSwitch.isChecked = cfg.masterEnabled
            pureBlackSwitch.isChecked = cfg.pureBlackEnabled
            adIdSwitch.isChecked = cfg.blockAdIdEnabled
        } finally {
            suppressSwitchEvents = false
        }
    }

    private fun bindPlanDetails() {
        val plan = runCatching {
            assets.open(HushGramPlan.ASSET_NAME).use { HushGramPlan.load(it) }
        }.getOrNull()

        val igInfo = App.getInstagramPackageInfo(this)
        val installedVer = if (igInfo != null) {
            "${igInfo.versionName} (${igInfo.longVersionCode})"
        } else {
            "Not installed"
        }

        if (plan == null) {
            targetInfoText.text = "Installed Instagram: $installedVer\nPlan asset missing!"
            patchSummaryText.text = "Could not load hushgram_plan.bin"
            patchListText.text = ""
            return
        }

        val versionMatch = igInfo?.longVersionCode == plan.targetVersionCode.toLong()
        val matchTag = if (versionMatch) "Exact match" else "Built for ${plan.targetVersionName}"
        targetInfoText.text =
            "Stock Meta-signed Instagram: $installedVer ($matchTag)\n" +
            "Signature untouched — all HushGram hooks run in-memory via Vector."

        val prefixCount = plan.units.count { it.kind == HushGramPlan.KIND_HOOK_PREFIX }
        val suffixCount = plan.units.count { it.kind == HushGramPlan.KIND_HOOK_SUFFIX }
        val fullCount = plan.units.count { it.kind == HushGramPlan.KIND_HOOK_FULL }
        val stubCount = plan.units.count { it.kind == HushGramPlan.KIND_STUB }

        patchSummaryText.text =
            "${plan.activePatches.size} ported Morphe patches active • " +
            "${prefixCount + suffixCount} fast ART hooks, $fullCount mid-method VM hooks, " +
            "$stubCount extension stubs, + native framework & resource hooks."

        patchListText.text = plan.activePatches.joinToString("\n") { "• $it" }
    }

    private fun openHushGramSettingsInInstagram() {
        if (App.getInstagramPackageInfo(this) == null) {
            Toast.makeText(this, "Instagram is not installed.", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            component = ComponentName(
                HushGramVectorConfig.TARGET_PACKAGE,
                HushGramVectorConfig.TARGET_MAIN_ACTIVITY,
            )
            putExtra(SettingsEntry.EXTRA_OPEN_SETTINGS, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }.onFailure { t ->
            Toast.makeText(this, "Could not open Instagram: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun openInstagram() {
        val intent = packageManager.getLaunchIntentForPackage(HushGramVectorConfig.TARGET_PACKAGE)
        if (intent == null) {
            Toast.makeText(this, "Instagram is not installed.", Toast.LENGTH_SHORT).show()
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    private fun updateVectorStatus(service: XposedService?) {
        if (service == null) {
            statusTitle.text = "Vector service not connected"
            statusSubtitle.text =
                "Enable HushGram Vector in Vector Manager and scope it to Instagram (com.instagram.android)."
            requestScopeButton.visibility = View.GONE
            hotReloadButton.visibility = View.GONE
            return
        }

        val scope = runCatching { service.scope }.getOrDefault(emptyList())
        val igScoped = scope.contains(HushGramVectorConfig.TARGET_PACKAGE)

        statusTitle.text = if (igScoped) {
            "Active via ${service.frameworkName} (API ${service.apiVersion})"
        } else {
            "Connected to ${service.frameworkName} — scope needed"
        }

        statusSubtitle.text = if (igScoped) {
            "${service.frameworkVersion} • Instagram scoped. Open HushGram Settings directly or long-press the Instagram logo inside the app."
        } else {
            "${service.frameworkVersion} • Tap below to add com.instagram.android to module scope."
        }

        requestScopeButton.visibility = if (igScoped) View.GONE else View.VISIBLE
        requestScopeButton.setOnClickListener {
            service.requestScope(
                listOf(HushGramVectorConfig.TARGET_PACKAGE),
                object : XposedService.OnScopeEventListener {
                    override fun onScopeRequestApproved(approved: List<String>) {
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "Instagram added to scope!", Toast.LENGTH_SHORT).show()
                            updateVectorStatus(service)
                        }
                    }

                    override fun onScopeRequestFailed(message: String) {
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "Scope request failed: $message", Toast.LENGTH_LONG).show()
                        }
                    }
                },
            )
        }

        if (service.apiVersion >= XposedService.API_102 && igScoped) {
            val targets = runCatching { service.runningTargets }.getOrDefault(emptyList())
            if (targets.isNotEmpty()) {
                hotReloadButton.visibility = View.VISIBLE
                hotReloadButton.setOnClickListener {
                    for (target in targets) {
                        service.hotReloadModule(target, null) { t, result ->
                            runOnUiThread {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Hot reload ${t.processName}: ${result.status}",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }
                }
            } else {
                hotReloadButton.visibility = View.GONE
            }
        } else {
            hotReloadButton.visibility = View.GONE
        }
    }
}
