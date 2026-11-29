package com.pixelroot.hushgram.extractor

import app.morphe.patcher.extensions.EditRecorder
import app.morphe.patcher.patch.BytecodePatch
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.ResourcePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import java.io.File
import java.lang.reflect.Modifier
import java.util.zip.ZipFile

private val SKIP_PATCH_NAMES = setOf(
    "Install next to Instagram",
    "Change version code",
    "Restore trust on re-signed builds",
    "Start on x86 devices",
)

fun discoverAllPatches(classesDir: File): List<Patch> {
    val patches = LinkedHashMap<String, Patch>()
    val unnamed = LinkedHashSet<Patch>()
    val cl = Thread.currentThread().contextClassLoader
    classesDir.walkTopDown()
        .filter { it.isFile && it.extension == "class" }
        .forEach { file ->
            val rel = file.relativeTo(classesDir).invariantSeparatorsPath
            if (!rel.startsWith("app/morphe/patches/instagram/")) return@forEach
            val className = rel.removeSuffix(".class").replace('/', '.')
            runCatching {
                val clazz = Class.forName(className, false, cl)
                for (method in clazz.declaredMethods) {
                    if (!Modifier.isStatic(method.modifiers)) continue
                    if (method.parameterCount != 0) continue
                    if (!method.name.startsWith("get")) continue
                    if (!Patch::class.java.isAssignableFrom(method.returnType)) continue
                    method.isAccessible = true
                    val p = method.invoke(null) as? Patch ?: continue
                    val nm = p.name
                    if (nm != null) {
                        patches[nm] = p
                    } else {
                        unnamed += p
                    }
                }
            }
        }
    return patches.values.sortedBy { it.name ?: "" }
}

fun loadApkAndExtension(apkFile: File, extDexFile: File): BytecodePatchContext {
    val t0 = System.currentTimeMillis()
    val opcodes = Opcodes.forApi(35)
    val allClasses = ArrayList<ClassDef>(220_000)

    ZipFile(apkFile).use { zip ->
        val dexEntries = zip.entries().asSequence()
            .filter { !it.isDirectory && it.name.matches(Regex("""classes\d*\.dex""")) }
            .sortedBy { entry ->
                val num = entry.name.removePrefix("classes").removeSuffix(".dex")
                if (num.isEmpty()) 1 else num.toInt()
            }
            .toList()
        println("Loading ${dexEntries.size} DEX files from ${apkFile.name}...")
        for (entry in dexEntries) {
            val bytes = zip.getInputStream(entry).use { it.readBytes() }
            val dex = DexBackedDexFile(opcodes, bytes)
            allClasses.addAll(dex.classes)
        }
    }

    val extDex = DexFileFactory.loadDexFile(extDexFile, opcodes)
    allClasses.addAll(extDex.classes)
    val t1 = System.currentTimeMillis()
    println("Loaded ${allClasses.size} classes in ${t1 - t0} ms; building indices...")
    val ctx = BytecodePatchContext(allClasses)
    val t2 = System.currentTimeMillis()
    println("Indexed ${allClasses.size} classes in ${t2 - t1} ms.")
    return ctx
}

fun main(args: Array<String>) {
    val isProbe = args.firstOrNull() == "--probe"
    val positional = if (isProbe) args.drop(1) else args.toList()
    val apkPath = positional.getOrNull(0) ?: System.getenv("INSTAGRAM_APK")
        ?: error("Provide Instagram base.apk path as arg[0] or INSTAGRAM_APK env var")
    val extDexPath = positional.getOrNull(1) ?: System.getenv("HUSHGRAM_EXT_DEX")
        ?: error("Provide compiled HushGram extension classes.dex path as arg[1] or HUSHGRAM_EXT_DEX env var")

    if (isProbe) {
        val ctx = loadApkAndExtension(File(apkPath), File(extDexPath))
        runProbe458(ctx)
        return
    }
    val classesDir = File(positional.getOrNull(2) ?: "build/classes/kotlin/main")
    val outDir = File(positional.getOrNull(3) ?: "build/extracted")
    outDir.mkdirs()

    val namedPatches = discoverAllPatches(classesDir)
    println("Discovered ${namedPatches.size} named HushGram patches.")

    val ctx = loadApkAndExtension(File(apkPath), File(extDexPath))

    // Run patches in topological dependency order!
    val executed = LinkedHashSet<Patch>()
    val succeeded = mutableListOf<String>()
    val skipped = mutableListOf<String>()
    val failed = linkedMapOf<String, String>()

    // Pre-set AccentTheme.accentAttributes (actual color remapping happens dynamically at runtime in Vector)
    runCatching {
        val accentCls = Class.forName("app.morphe.patches.instagram.misc.theme.AccentThemeKt")
        val setter = accentCls.declaredMethods.firstOrNull { it.name == "setAccentAttributes" }
        setter?.apply { isAccessible = true; invoke(null, "igds_color_link") }
    }

    fun runPatch(p: Patch): Boolean {
        if (p in executed) return p.name == null || p.name !in failed
        executed += p

        val label = p.name ?: "<dep:${p.hashCode()}>"
        if (p.name != null && p.name in SKIP_PATCH_NAMES) {
            skipped += p.name!!
            return true
        }

        // Run bytecode dependencies first (skip resourcePatch deps since we handle resources at runtime)
        for (dep in p.dependencies) {
            if (dep is ResourcePatch) continue
            if (!runPatch(dep)) {
                if (p.name != null) {
                    failed[p.name!!] = "Dependency failed: ${dep.name ?: dep}"
                }
                return false
            }
        }

        if (p is ResourcePatch) {
            if (p.name != null) {
                succeeded += "${p.name} (resource -> runtime hook)"
            }
            return true
        }

        val bp = p as BytecodePatch
        EditRecorder.currentPatchName = label
        return try {
            bp.executeBlock?.invoke(ctx)
            if (p.name != null) {
                succeeded += p.name!!
            }
            true
        } catch (t: Throwable) {
            val msg = t.message ?: t.toString()
            if (p.name != null) {
                failed[p.name!!] = "${t::class.java.simpleName}: $msg"
            } else {
                println("  [WARN] Unnamed dep failed: $msg")
                t.printStackTrace(System.out)
            }
            false
        }
    }

    val tStart = System.currentTimeMillis()
    for (p in namedPatches) {
        runPatch(p)
    }
    val elapsed = System.currentTimeMillis() - tStart

    println("\n================ EXTRACTION REPORT (${elapsed} ms) ================")
    println("Succeeded: ${succeeded.size} / ${namedPatches.size - skipped.size} applicable (${skipped.size} repack-only skipped)")
    println("Failed:    ${failed.size}")

    if (failed.isNotEmpty()) {
        println("\n--- FAILED PATCHES ON INSTAGRAM 458.0.0.0.67 ---")
        for ((name, reason) in failed) {
            println("  [FAIL] $name => $reason")
        }
    }

    // Summarize mutated Instagram methods vs mutated Extension methods
    val igMutated = mutableListOf<MutableMethod>()
    val extMutated = mutableListOf<MutableMethod>()
    val statusMutated = mutableListOf<MutableMethod>()

    for ((type, mcls) in ctx.mutableClasses) {
        for (m in mcls.methods) {
            if (!m.wasMutated) continue
            when {
                type == "Lapp/hushgram/extension/instagram/settings/SettingsStatus;" -> statusMutated += m
                type.startsWith("Lapp/hushgram/extension/") -> extMutated += m
                else -> igMutated += m
            }
        }
    }

    println("\n--- MUTATION SUMMARY ---")
    println("SettingsStatus methods rewritten: ${statusMutated.size}")
    println("Extension stub methods rewritten: ${extMutated.size}")
    println("Instagram target methods hooked:  ${igMutated.size}")
    println("Total recorded instruction edits: ${EditRecorder.edits.size}")

    val byPatch = EditRecorder.edits
        .filter { !it.definingClass.startsWith("Lapp/hushgram/extension/") }
        .groupBy { it.patchName }
        .entries.sortedByDescending { it.value.map { e -> "${e.definingClass}->${e.methodName}(${e.parameterTypes.joinToString("")})" }.distinct().size }
    println("\n--- INSTAGRAM METHODS MUTATED PER PATCH ---")
    for ((pname, edits) in byPatch) {
        val mCount = edits.map { "${it.definingClass}->${it.methodName}(${it.parameterTypes.joinToString("")})" }.distinct().size
        val ops = edits.groupBy { it.op }.mapValues { it.value.size }
        println("  %-42s : %3d methods | ops=%s".format(pname, mCount, ops))
    }

    // Write detailed report to file
    val reportFile = File(outDir, "extraction_report.txt")
    reportFile.writeText(buildString {
        appendLine("Succeeded (${succeeded.size}):")
        succeeded.forEach { appendLine("  OK: $it") }
        appendLine("\nSkipped (${skipped.size}):")
        skipped.forEach { appendLine("  SKIP: $it") }
        appendLine("\nFailed (${failed.size}):")
        failed.forEach { (k, v) -> appendLine("  FAIL: $k => $v") }
        appendLine("\nInstagram methods mutated (${igMutated.size}):")
        igMutated.sortedBy { "${it.definingClass}->${it.name}" }.forEach { m ->
            val origSize = m.originalImplementation?.instructions?.count() ?: 0
            val newSize = m.implementation?.instructions?.size ?: 0
            appendLine("  ${m.definingClass}->${m.name}(${m.parameterTypes.joinToString("")})${m.returnType}  [orig=$origSize -> new=$newSize]")
        }
        appendLine("\nExtension stubs mutated (${extMutated.size}):")
        extMutated.sortedBy { "${it.definingClass}->${it.name}" }.forEach { m ->
            appendLine("  ${m.definingClass}->${m.name}(${m.parameterTypes.joinToString("")})${m.returnType}")
        }
    })
    println("Wrote full report to ${reportFile.absolutePath}")

    // Export binary Vector hook plan + generated HushGram extension sources into :app!
    val rootDir = File("..").canonicalFile
    VectorExporter.exportAll(
        ctx = ctx,
        succeededPatches = succeeded,
        baseExtSrcDir = File(rootDir, "extension-base-src"),
        generatedExtSrcDir = File(rootDir, "app/src/generated/java"),
        planOutFile = File(rootDir, "app/src/main/assets/hushgram_plan.bin"),
    )
}
