package com.pixelroot.hushgram.xposed

import android.content.SharedPreferences
import android.util.Log
import com.pixelroot.hushgram.HushGramVectorConfig
import com.pixelroot.hushgram.runtime.CompiledUnit
import com.pixelroot.hushgram.runtime.DalvikVm
import com.pixelroot.hushgram.runtime.HushGramPlan
import com.pixelroot.hushgram.runtime.StubBridge
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Executable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Native Vector (`libxposed` API 101/102) entry point for HushGram.
 *
 * Hooks directly into stock Meta-signed `com.instagram.android` in memory without modifying or
 * re-signing the Instagram APK:
 * - Loads `assets/hushgram_plan.bin` extracted from HushGram's Morphe patches.
 * - Wires [StubBridge] + [DalvikVm] so HushGram's Java extension code and compiled bytecode hooks
 *   run transparently inside Instagram's process.
 * - Installs fast `PREFIX` / `SUFFIX` hooks, full mid-method `FULL` VM hooks, and native ART
 *   [FrameworkRuntimeHooks] (replacing 387 framework call-site rewrites and resource/manifest patches).
 */
class HushGramVectorModule : XposedModule() {

    private val hookHandles = CopyOnWriteArrayList<XposedInterface.HookHandle>()
    private val hooksInstalled = AtomicBoolean(false)

    @Volatile
    private var activeConfig: HushGramVectorConfig = HushGramVectorConfig()

    @Volatile
    private var remotePrefs: SharedPreferences? = null

    @Volatile
    private var remotePrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        log(
            Log.INFO,
            TAG,
            "Loaded in process=${param.processName} via $frameworkName ($frameworkVersion) API $apiVersion",
        )
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != HushGramVectorConfig.TARGET_PACKAGE) {
            if (apiVersion >= XposedInterface.API_102) {
                runCatching { detach() }
            }
            return
        }

        // Instagram ships multiple split APKs; Vector may invoke onPackageReady per split.
        // Only install our hooks once per process.
        if (!hooksInstalled.compareAndSet(false, true)) {
            return
        }

        initRemotePreferences()
        if (!activeConfig.masterEnabled) {
            log(Log.INFO, TAG, "HushGram Vector module disabled in companion app; skipping hooks.")
            return
        }

        val apkPath = moduleApplicationInfo.sourceDir
        val plan = runCatching { HushGramPlan.loadFromApk(apkPath) }.getOrElse { t ->
            log(Log.ERROR, TAG, "Failed to load hushgram_plan.bin from $apkPath", t)
            return
        }

        val appCl = param.classLoader
        val modCl = this::class.java.classLoader ?: HushGramVectorModule::class.java.classLoader!!
        val vm = DalvikVm(this, appCl, modCl)
        StubBridge.initialize(plan, vm)

        val fwInstalled = FrameworkRuntimeHooks.install(
            xposed = this,
            appClassLoader = appCl,
            configProvider = { activeConfig },
            handles = hookHandles,
        )

        var prefixOk = 0
        var suffixOk = 0
        var fullOk = 0
        var failed = 0

        for (unit in plan.units) {
            if (unit.kind == HushGramPlan.KIND_STUB) continue
            val exec = resolveExecutable(unit, vm)
            if (exec == null) {
                failed++
                log(Log.WARN, TAG, "Could not resolve target for unit #${unit.id}: ${unit.signature}")
                continue
            }

            val ok = when (unit.kind) {
                HushGramPlan.KIND_HOOK_PREFIX -> installPrefixHook(exec, unit, vm)
                HushGramPlan.KIND_HOOK_SUFFIX -> installSuffixHook(exec, unit, vm)
                HushGramPlan.KIND_HOOK_FULL -> installFullHook(exec, unit, vm)
                else -> false
            }
            if (ok) {
                when (unit.kind) {
                    HushGramPlan.KIND_HOOK_PREFIX -> prefixOk++
                    HushGramPlan.KIND_HOOK_SUFFIX -> suffixOk++
                    HushGramPlan.KIND_HOOK_FULL -> fullOk++
                }
            } else {
                failed++
            }
        }

        log(
            Log.INFO,
            TAG,
            "HushGram Vector ready for Instagram ${plan.targetVersionName} (${plan.targetVersionCode}): " +
                "${plan.activePatches.size} active patches | " +
                "hooks installed: fw=$fwInstalled, prefix=$prefixOk, suffix=$suffixOk, full=$fullOk (skipped=$failed)",
        )
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        runCatching {
            val prefs = remotePrefs
            val listener = remotePrefsListener
            if (prefs != null && listener != null) {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        return true
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        hooksInstalled.set(false)
        val oldHandles = hookHandles.toList()
        hookHandles.clear()
        for (h in oldHandles) {
            runCatching { h.unhook() }
        }
        log(Log.INFO, TAG, "Unhooked ${oldHandles.size} hooks during hot reload")
    }

    private fun initRemotePreferences() {
        runCatching {
            val prefs = getRemotePreferences(HushGramVectorConfig.PREFS_GROUP)
            remotePrefs = prefs
            activeConfig = HushGramVectorConfig.readFrom(prefs)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
                activeConfig = HushGramVectorConfig.readFrom(sp)
            }
            remotePrefsListener = listener
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }.onFailure { t ->
            log(Log.WARN, TAG, "RemotePreferences unavailable, using defaults: ${t.message}")
        }
    }

    private fun resolveExecutable(unit: CompiledUnit, vm: DalvikVm): Executable? {
        return runCatching {
            val clazz = vm.resolveClass("L${unit.definingClass.replace('.', '/')};")
            val paramClasses = Array(unit.paramTypes.size) { vm.resolveClass(unit.paramTypes[it]) }
            if (unit.methodName == "<init>") {
                clazz.getDeclaredConstructor(*paramClasses)
            } else {
                clazz.getDeclaredMethod(unit.methodName, *paramClasses)
            }
        }.getOrNull()
    }

    private fun installPrefixHook(exec: Executable, unit: CompiledUnit, vm: DalvikVm): Boolean {
        val errCount = AtomicInteger(0)
        return runCatching {
            hookHandles += hook(exec)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val args = Array(unit.paramTypes.size) { i -> chain.getArg(i) }
                    val outcome = try {
                        vm.executePrefix(unit, chain.thisObject, args)
                    } catch (t: Throwable) {
                        if (errCount.incrementAndGet() <= MAX_LOGGED_ERRORS_PER_HOOK) {
                            log(Log.WARN, TAG, "PREFIX #${unit.id} ${unit.signature} threw; falling back", t)
                        }
                        return@intercept chain.proceed()
                    }
                    when (outcome) {
                        is DalvikVm.PrefixOutcome.EarlyReturn -> outcome.value
                        is DalvikVm.PrefixOutcome.Fallthrough -> chain.proceed(outcome.updatedArgs)
                    }
                }
            true
        }.onFailure { t ->
            log(Log.WARN, TAG, "Failed to install PREFIX #${unit.id} ${unit.signature}: ${t.message}")
        }.getOrDefault(false)
    }

    private fun installSuffixHook(exec: Executable, unit: CompiledUnit, vm: DalvikVm): Boolean {
        val errCount = AtomicInteger(0)
        return runCatching {
            hookHandles += hook(exec)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val args = Array(unit.paramTypes.size) { i -> chain.getArg(i) }
                    val origResult = chain.proceed()
                    try {
                        vm.executeSuffix(unit, chain.thisObject, args, origResult)
                    } catch (t: Throwable) {
                        if (errCount.incrementAndGet() <= MAX_LOGGED_ERRORS_PER_HOOK) {
                            log(Log.WARN, TAG, "SUFFIX #${unit.id} ${unit.signature} threw; returning original", t)
                        }
                        origResult
                    }
                }
            true
        }.onFailure { t ->
            log(Log.WARN, TAG, "Failed to install SUFFIX #${unit.id} ${unit.signature}: ${t.message}")
        }.getOrDefault(false)
    }

    private fun installFullHook(exec: Executable, unit: CompiledUnit, vm: DalvikVm): Boolean {
        val errCount = AtomicInteger(0)
        return runCatching {
            hookHandles += hook(exec)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val args = Array(unit.paramTypes.size) { i -> chain.getArg(i) }
                    try {
                        vm.executeFull(unit, chain.thisObject, args)
                    } catch (t: Throwable) {
                        if (errCount.incrementAndGet() <= MAX_LOGGED_ERRORS_PER_HOOK) {
                            log(Log.WARN, TAG, "FULL #${unit.id} ${unit.signature} threw; falling back to stock", t)
                        }
                        chain.proceed()
                    }
                }
            true
        }.onFailure { t ->
            log(Log.WARN, TAG, "Failed to install FULL #${unit.id} ${unit.signature}: ${t.message}")
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "HushGramVector"
        private const val MAX_LOGGED_ERRORS_PER_HOOK = 5
    }
}
