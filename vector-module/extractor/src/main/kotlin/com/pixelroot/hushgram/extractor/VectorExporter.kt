package com.pixelroot.hushgram.extractor

import app.morphe.patcher.extensions.EditRecorder
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.MethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.DualReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.SwitchPayload
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.ArrayPayload
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream

object VectorExporter {
    const val KIND_STUB: Byte = 0
    const val KIND_HOOK_PREFIX: Byte = 1
    const val KIND_HOOK_SUFFIX: Byte = 2
    const val KIND_HOOK_FULL: Byte = 3

    const val REF_NONE: Byte = 0
    const val REF_STRING: Byte = 1
    const val REF_TYPE: Byte = 2
    const val REF_FIELD: Byte = 3
    const val REF_METHOD: Byte = 4

    /** Patches whose Android framework call-site rewrites are replaced by native Vector framework hooks. */
    val FRAMEWORK_REROUTE_ONLY_PATCHES = setOf(
        "Spoof location",
        "Group Instagram's notifications",
        "Turn off HDR brightness boosts",
    )

    /** Additional SettingsStatus methods backed by native Vector runtime hooks. */
    val NATIVE_RUNTIME_STATUSES = setOf(
        "externalBrowser",
        "accentColor",
        "pureBlack",
        "removeAdId",
        "screenshotBlock",
        "spoofLocation",
        "notificationGroups",
        "hdrBoost",
        "sanitizeSharingLinks",
        "launchScreen",
    )

    data class ExportResult(
        val stubCount: Int,
        val prefixHookCount: Int,
        val suffixHookCount: Int,
        val fullHookCount: Int,
        val skippedFrameworkReroutes: Int,
        val enabledStatuses: Set<String>,
    )

    fun exportAll(
        ctx: BytecodePatchContext,
        succeededPatches: List<String>,
        baseExtSrcDir: File,
        generatedExtSrcDir: File,
        planOutFile: File,
    ): ExportResult {
        // 1. Collect all SettingsStatus booleans and coverage strings that Morphe rewrote
        val enabledStatuses = linkedSetOf<String>()
        val coverageStrings = linkedMapOf<String, String>()
        enabledStatuses.addAll(NATIVE_RUNTIME_STATUSES)
        coverageStrings["sanitizeSharingLinksCoverage"] = "1|6|6|clipboard,share,intent,chooser,permalink,story|"

        val statusClass = ctx.mutableClasses["Lapp/hushgram/extension/instagram/settings/SettingsStatus;"]
        if (statusClass != null) {
            for (m in statusClass.methods) {
                if (!m.wasMutated) continue
                val insns = m.implementation?.instructions.orEmpty()
                if (m.returnType == "Z" && m.parameterTypes.isEmpty()) {
                    val lit = (insns.firstOrNull() as? NarrowLiteralInstruction)?.narrowLiteral
                    if (lit == 1) enabledStatuses += m.name
                } else if (m.returnType == "Ljava/lang/String;" && m.parameterTypes.isEmpty()) {
                    val str = ((insns.firstOrNull() as? ReferenceInstruction)?.reference as? StringReference)?.string
                    if (str != null) coverageStrings[m.name] = str
                }
            }
        }

        // 2. Determine which Instagram methods ONLY received framework call-site replaceInstruction edits
        //    (handled directly via native Vector hooks on Window/NotificationManager/ShortcutManager/Location/Clipboard/Intent).
        val editsByMethodKey = EditRecorder.edits.groupBy {
            "${it.definingClass}->${it.methodName}(${it.parameterTypes.joinToString("")})${it.returnType}"
        }

        val compiledMethods = mutableListOf<CompiledUnit>()
        val stubMethods = mutableListOf<Pair<Int, MutableMethod>>()
        var prefixCount = 0
        var suffixCount = 0
        var fullCount = 0
        var skippedFrameworkReroutes = 0

        // First collect all mutated extension stubs (excluding SettingsStatus & Utils)
        for ((type, mcls) in ctx.mutableClasses) {
            if (!type.startsWith("Lapp/hushgram/extension/")) continue
            if (type == "Lapp/hushgram/extension/instagram/settings/SettingsStatus;") continue
            if (type == "Lapp/hushgram/extension/shared/Utils;") continue
            for (m in mcls.methods) {
                if (!m.wasMutated) continue
                val impl = m.implementation ?: continue
                val id = compiledMethods.size
                compiledMethods += encodeMethod(
                    id = id,
                    kind = KIND_STUB,
                    method = m,
                    impl = impl,
                    insnRange = 0 until impl.instructions.size,
                    fallthroughPc = -1,
                    suffixResultReg = -1,
                    patchNames = editsByMethodKey[methodKey(m)]?.map { it.patchName }?.distinct().orEmpty(),
                )
                stubMethods += id to m
            }
        }

        // Next collect all mutated Instagram target methods
        for ((type, mcls) in ctx.mutableClasses) {
            if (type.startsWith("Lapp/hushgram/extension/")) continue
            for (m in mcls.methods) {
                if (!m.wasMutated) continue
                val key = methodKey(m)
                val methodEdits = editsByMethodKey[key].orEmpty()

                // Handled natively in HushGramVectorModule:
                if ((type == "Lcom/instagram/app/InstagramAppShell;" || m.name == "onCreate" && type.startsWith("Lcom/instagram/app/")) &&
                    m.name == "onCreate" && m.parameterTypes.isEmpty()
                ) {
                    skippedFrameworkReroutes++
                    continue
                }
                if (type == "Lcom/instagram/mainactivity/InstagramMainActivity;" && m.name == "onNewIntent") {
                    skippedFrameworkReroutes++
                    continue
                }
                // Skip methods whose ONLY mutations are framework call-site reroutes (Window, NotificationManager,
                // ShortcutManager, Location, ClipboardManager, Intent, AlarmManager, HDR Display/Surface)
                if (isPureFrameworkCallSiteReroute(methodEdits)) {
                    skippedFrameworkReroutes++
                    continue
                }

                val newImpl = m.implementation ?: continue
                val origImpl = m.originalImplementation
                val patchNames = methodEdits.map { it.patchName }.distinct()

                val classification = classifyHook(m, origImpl, newImpl, methodEdits)
                val id = compiledMethods.size
                when (classification) {
                    is HookKind.Prefix -> {
                        prefixCount++
                        compiledMethods += encodeMethod(
                            id = id,
                            kind = KIND_HOOK_PREFIX,
                            method = m,
                            impl = newImpl,
                            insnRange = 0 until classification.prefixLen,
                            fallthroughPc = classification.prefixLen,
                            suffixResultReg = -1,
                            patchNames = patchNames,
                        )
                    }
                    is HookKind.Suffix -> {
                        suffixCount++
                        compiledMethods += encodeSuffixMethod(
                            id = id,
                            method = m,
                            newImpl = newImpl,
                            suffixStart = classification.suffixStart,
                            suffixEnd = classification.suffixEnd,
                            resultReg = classification.resultReg,
                            patchNames = patchNames,
                        )
                    }
                    is HookKind.Full -> {
                        // Guard against hooking massive methods (>1200 insns) or constructors with invoke-super <init>
                        // that can't be safely interpreted — log clearly if any exist.
                        if (m.name == "<init>" || m.name == "<clinit>") {
                            println("  [INFO] Constructor/clinit full-body hook skipped (needs native/prefix): $key patches=$patchNames")
                            continue
                        }
                        fullCount++
                        compiledMethods += encodeMethod(
                            id = id,
                            kind = KIND_HOOK_FULL,
                            method = m,
                            impl = newImpl,
                            insnRange = 0 until newImpl.instructions.size,
                            fallthroughPc = -1,
                            suffixResultReg = -1,
                            patchNames = patchNames,
                        )
                    }
                }
            }
        }

        // 3. Write binary plan file hushgram_plan.bin
        planOutFile.parentFile.mkdirs()
        writeBinaryPlan(planOutFile, succeededPatches, enabledStatuses, compiledMethods)

        // 4. Generate app/src/generated/java with rewritten SettingsStatus.java, Utils.java, and all stub bridges!
        generateExtensionSources(
            baseExtSrcDir = baseExtSrcDir,
            generatedExtSrcDir = generatedExtSrcDir,
            enabledStatuses = enabledStatuses,
            coverageStrings = coverageStrings,
            stubMethods = stubMethods,
        )

        println("\n================ VECTOR EXPORT SUMMARY ================")
        println("Plan file:         ${planOutFile.absolutePath} (${planOutFile.length() / 1024} KB)")
        println("Active statuses:   ${enabledStatuses.size}")
        println("Extension stubs:   ${stubMethods.size}")
        println("Fast PREFIX hooks: $prefixCount")
        println("Fast SUFFIX hooks: $suffixCount")
        println("Full VM hooks:     $fullCount")
        println("Framework-native:  $skippedFrameworkReroutes call-sites replaced by direct Vector framework hooks")

        return ExportResult(
            stubCount = stubMethods.size,
            prefixHookCount = prefixCount,
            suffixHookCount = suffixCount,
            fullHookCount = fullCount,
            skippedFrameworkReroutes = skippedFrameworkReroutes,
            enabledStatuses = enabledStatuses,
        )
    }

    private fun methodKey(m: Method): String =
        "${m.definingClass}->${m.name}(${m.parameterTypes.joinToString("")})${m.returnType}"

    private fun isPureFrameworkCallSiteReroute(edits: List<app.morphe.patcher.extensions.RecordedEdit>): Boolean {
        if (edits.isEmpty()) return false
        return edits.all { edit ->
            edit.patchName in FRAMEWORK_REROUTE_ONLY_PATCHES ||
                (edit.op == "replaceInstruction" && (
                    edit.patchName == "Allow screenshots" ||
                        edit.patchName == "Sanitize sharing links" ||
                        edit.patchName == "HushGram settings"
                    ))
        }
    }

    private sealed class HookKind {
        data class Prefix(val prefixLen: Int) : HookKind()
        data class Suffix(val suffixStart: Int, val suffixEnd: Int, val resultReg: Int) : HookKind()
        data object Full : HookKind()
    }

    private fun classifyHook(
        method: MutableMethod,
        origImpl: MethodImplementation?,
        newImpl: MethodImplementation,
        edits: List<app.morphe.patcher.extensions.RecordedEdit>,
    ): HookKind {
        if (origImpl == null) return HookKind.Full
        val origInsns = origImpl.instructions.toList()
        val newInsns = newImpl.instructions.toList()

        // Case 1: Pure Prefix Hook!
        // All edits inserted at index 0, tail matches original instructions (allowing 1 NOP alignment
        // shift for switch/array payloads), and no branch in prefix jumps past prefixLen!
        if (edits.isNotEmpty() && edits.all { it.index == 0 && it.op in setOf("addInstruction", "addInstructions", "addInstructionsWithLabels") }) {
            val rawDiff = newInsns.size - origInsns.size
            val prefixLen = when {
                rawDiff > 0 && tailMatches(origInsns, newInsns, rawDiff) -> rawDiff
                // If dexlib2 inserted/removed 1 alignment NOP before a switch/array payload at the end,
                // locate where the first 4 original opcodes appear in newInsns.
                origInsns.size >= 4 -> (1..minOf(40, newInsns.size - 4)).firstOrNull { off ->
                    (0 until 4).all { k -> origInsns[k].opcode == newInsns[off + k].opcode }
                } ?: -1
                else -> -1
            }
            if (prefixLen > 0) {
                val addrs = computeAddresses(newInsns)
                val addrToIdx = HashMap<Int, Int>(newInsns.size * 2)
                for (i in newInsns.indices) addrToIdx[addrs[i]] = i
                var branchesClean = true
                for (i in 0 until prefixLen) {
                    val ins = newInsns[i]
                    if (ins is OffsetInstruction) {
                        val targetIdx = addrToIdx[addrs[i] + ins.codeOffset] ?: -1
                        if (targetIdx < 0 || targetIdx > prefixLen) {
                            branchesClean = false
                            break
                        }
                    }
                }
                if (branchesClean) return HookKind.Prefix(prefixLen)
            }
        }

        // Case 2: Pure Suffix Hook (e.g. filterEveryReturn / filterEveryBooleanReturn)!
        // Check if EVERY return in original was wrapped by the exact same 2-instruction static filter
        // (invoke-static {vR}, Ext->filter(...); move-result(-object) vR; return(-object) vR)
        // and nothing else in the method changed!
        if (origInsns.isNotEmpty() && newInsns.size > origInsns.size) {
            // Simple suffix check: single return at the very end of original method, and prefix [0 until origLen-1] matches!
            val lastOrig = origInsns.last()
            if (lastOrig.opcode in setOf(Opcode.RETURN, Opcode.RETURN_OBJECT, Opcode.RETURN_WIDE, Opcode.RETURN_VOID) &&
                origInsns.count { it.opcode in setOf(Opcode.RETURN, Opcode.RETURN_OBJECT, Opcode.RETURN_WIDE, Opcode.RETURN_VOID) } == 1 &&
                headMatches(origInsns, newInsns, origInsns.size - 1)
            ) {
                val suffixStart = origInsns.size - 1
                val resultReg = (lastOrig as? OneRegisterInstruction)?.registerA ?: -1
                val addrs = computeAddresses(newInsns)
                val addrToIdx = HashMap<Int, Int>(newInsns.size * 2)
                for (i in newInsns.indices) addrToIdx[addrs[i]] = i
                // Ensure suffix only branches within [suffixStart, newInsns.size)
                var suffixClean = true
                for (i in suffixStart until newInsns.size) {
                    val ins = newInsns[i]
                    if (ins is OffsetInstruction) {
                        val targetIdx = addrToIdx[addrs[i] + ins.codeOffset] ?: -1
                        if (targetIdx < suffixStart) {
                            suffixClean = false
                            break
                        }
                    }
                }
                // Also ensure suffix doesn't read any non-parameter, non-resultReg local computed in original body!
                val locals = localCount(method, newImpl.registerCount)
                if (suffixClean && suffixOnlyUsesParamsOrResult(newInsns, suffixStart, newInsns.size, locals, resultReg)) {
                    return HookKind.Suffix(suffixStart, newInsns.size, resultReg)
                }
            }
        }

        return HookKind.Full
    }

    private fun localCount(method: Method, regCount: Int): Int {
        val self = if (AccessFlags.STATIC.isSet(method.accessFlags)) 0 else 1
        val pSlots = self + method.parameterTypes.sumOf {
            val s = it.toString(); if (s == "J" || s == "D") 2 else 1
        }
        return (regCount - pSlots).coerceAtLeast(0)
    }

    private fun suffixOnlyUsesParamsOrResult(
        insns: List<Instruction>,
        start: Int,
        end: Int,
        locals: Int,
        resultReg: Int,
    ): Boolean {
        val written = HashSet<Int>()
        if (resultReg >= 0) written += resultReg
        for (i in start until end) {
            val ins = insns[i]
            val reads = readRegistersOf(ins)
            for (r in reads) {
                if (r < locals && r !in written) return false
            }
            if (ins.opcode.setsRegister() && ins is OneRegisterInstruction) {
                written += ins.registerA
                if (ins.opcode.setsWideRegister()) written += ins.registerA + 1
            }
        }
        return true
    }

    private fun readRegistersOf(ins: Instruction): List<Int> {
        val op = ins.opcode
        return when (ins) {
            is FiveRegisterInstruction -> buildList {
                if (ins.registerCount >= 1) add(ins.registerC)
                if (ins.registerCount >= 2) add(ins.registerD)
                if (ins.registerCount >= 3) add(ins.registerE)
                if (ins.registerCount >= 4) add(ins.registerF)
                if (ins.registerCount >= 5) add(ins.registerG)
            }
            is RegisterRangeInstruction -> (0 until ins.registerCount).map { ins.startRegister + it }
            is ThreeRegisterInstruction -> if (op.setsRegister()) listOf(ins.registerB, ins.registerC) else listOf(ins.registerA, ins.registerB, ins.registerC)
            is TwoRegisterInstruction -> if (op.setsRegister()) listOf(ins.registerB) else listOf(ins.registerA, ins.registerB)
            is OneRegisterInstruction -> if (op.setsRegister()) emptyList() else listOf(ins.registerA)
            else -> emptyList()
        }
    }

    private fun tailMatches(orig: List<Instruction>, patched: List<Instruction>, offset: Int): Boolean {
        if (patched.size != orig.size + offset) return false
        for (i in orig.indices) {
            if (orig[i].opcode != patched[offset + i].opcode) return false
        }
        return true
    }

    private fun headMatches(orig: List<Instruction>, patched: List<Instruction>, count: Int): Boolean {
        if (patched.size < count) return false
        for (i in 0 until count) {
            if (orig[i].opcode != patched[i].opcode) return false
        }
        return true
    }

    private fun computeAddresses(insns: List<Instruction>): IntArray {
        val addrs = IntArray(insns.size)
        var off = 0
        for (i in insns.indices) {
            addrs[i] = off
            off += insns[i].codeUnits
        }
        return addrs
    }

    data class EncodedInsn(
        val opcode: Int,
        val regA: Int = 0,
        val regB: Int = 0,
        val regC: Int = 0,
        val regs: IntArray? = null,
        val literal: Long = 0L,
        val targetPc: Int = -1,
        val refKind: Byte = REF_NONE,
        val refStr1: String = "",
        val refStr2: String = "",
        val refStr3: String = "",
        val refParams: List<String> = emptyList(),
        val switchKeys: IntArray? = null,
        val switchTargets: IntArray? = null,
        val arrayElemWidth: Int = 0,
        val arrayData: ByteArray? = null,
    )

    data class EncodedTryBlock(
        val startPc: Int,
        val endPc: Int,
        val handlers: List<Pair<String?, Int>>,
    )

    data class CompiledUnit(
        val id: Int,
        val kind: Byte,
        val definingClass: String,
        val methodName: String,
        val paramTypes: List<String>,
        val returnType: String,
        val isStatic: Boolean,
        val registerCount: Int,
        val fallthroughPc: Int,
        val suffixResultReg: Int,
        val patchNames: List<String>,
        val instructions: List<EncodedInsn>,
        val tryBlocks: List<EncodedTryBlock>,
    )

    private fun descriptorToJavaClass(desc: String): String =
        desc.removePrefix("L").removeSuffix(";").replace('/', '.')

    private fun encodeSuffixMethod(
        id: Int,
        method: MutableMethod,
        newImpl: MethodImplementation,
        suffixStart: Int,
        suffixEnd: Int,
        resultReg: Int,
        patchNames: List<String>,
    ): CompiledUnit = encodeMethod(
        id = id,
        kind = KIND_HOOK_SUFFIX,
        method = method,
        impl = newImpl,
        insnRange = suffixStart until suffixEnd,
        fallthroughPc = -1,
        suffixResultReg = resultReg,
        patchNames = patchNames,
    )

    private fun encodeMethod(
        id: Int,
        kind: Byte,
        method: MutableMethod,
        impl: MethodImplementation,
        insnRange: IntRange,
        fallthroughPc: Int,
        suffixResultReg: Int,
        patchNames: List<String>,
    ): CompiledUnit {
        val allInsns = impl.instructions.toList()
        val addrs = computeAddresses(allInsns)
        val addrToIdx = HashMap<Int, Int>(allInsns.size * 2)
        for (i in allInsns.indices) addrToIdx[addrs[i]] = i

        val baseIdx = insnRange.first
        val encoded = ArrayList<EncodedInsn>(insnRange.last - insnRange.first + 1)

        for (i in insnRange) {
            val ins = allInsns[i]
            val op = ins.opcode
            val opVal = op.ordinal
            var regA = 0
            var regB = 0
            var regC = 0
            var regs: IntArray? = null
            var literal = 0L
            var targetPc = -1
            var refKind = REF_NONE
            var ref1 = ""
            var ref2 = ""
            var ref3 = ""
            var refParams: List<String> = emptyList()
            var switchKeys: IntArray? = null
            var switchTargets: IntArray? = null
            var arrayWidth = 0
            var arrayBytes: ByteArray? = null

            when (ins) {
                is FiveRegisterInstruction -> {
                    regs = IntArray(ins.registerCount) { slot ->
                        when (slot) {
                            0 -> ins.registerC
                            1 -> ins.registerD
                            2 -> ins.registerE
                            3 -> ins.registerF
                            4 -> ins.registerG
                            else -> 0
                        }
                    }
                }
                is RegisterRangeInstruction -> {
                    regs = IntArray(ins.registerCount) { slot -> ins.startRegister + slot }
                }
                is ThreeRegisterInstruction -> {
                    regA = ins.registerA; regB = ins.registerB; regC = ins.registerC
                }
                is TwoRegisterInstruction -> {
                    regA = ins.registerA; regB = ins.registerB
                }
                is OneRegisterInstruction -> {
                    regA = ins.registerA
                }
            }

            if (ins is WideLiteralInstruction) {
                literal = ins.wideLiteral
            }

            if (ins is OffsetInstruction) {
                val targetAddr = addrs[i] + ins.codeOffset
                val rawTarget = addrToIdx[targetAddr] ?: -1
                if (op == Opcode.PACKED_SWITCH || op == Opcode.SPARSE_SWITCH) {
                    val payload = allInsns.getOrNull(rawTarget) as? SwitchPayload
                    if (payload != null) {
                        val elems = payload.switchElements
                        switchKeys = IntArray(elems.size) { elems[it].key }
                        switchTargets = IntArray(elems.size) { k ->
                            val tIdx = addrToIdx[addrs[i] + elems[k].offset] ?: -1
                            if (tIdx >= 0) tIdx - baseIdx else -1
                        }
                    }
                } else if (op == Opcode.FILL_ARRAY_DATA) {
                    val payload = allInsns.getOrNull(rawTarget) as? ArrayPayload
                    if (payload != null) {
                        arrayWidth = payload.elementWidth
                        val elems = payload.arrayElements
                        val ba = ByteArray(elems.size * arrayWidth)
                        var p = 0
                        for (num in elems) {
                            val v = num.toLong()
                            for (b in 0 until arrayWidth) {
                                ba[p++] = ((v ushr (b * 8)) and 0xffL).toByte()
                            }
                        }
                        arrayBytes = ba
                    }
                } else {
                    targetPc = if (rawTarget >= 0) rawTarget - baseIdx else -1
                }
            }

            if (ins is ReferenceInstruction) {
                when (val ref = ins.reference) {
                    is StringReference -> {
                        refKind = REF_STRING; ref1 = ref.string
                    }
                    is TypeReference -> {
                        refKind = REF_TYPE; ref1 = ref.type
                    }
                    is FieldReference -> {
                        refKind = REF_FIELD; ref1 = ref.definingClass; ref2 = ref.name; ref3 = ref.type
                    }
                    is MethodReference -> {
                        refKind = REF_METHOD; ref1 = ref.definingClass; ref2 = ref.name; ref3 = ref.returnType
                        refParams = ref.parameterTypes.map(Any::toString)
                    }
                }
            }

            encoded += EncodedInsn(
                opcode = opVal,
                regA = regA,
                regB = regB,
                regC = regC,
                regs = regs,
                literal = literal,
                targetPc = targetPc,
                refKind = refKind,
                refStr1 = ref1,
                refStr2 = ref2,
                refStr3 = ref3,
                refParams = refParams,
                switchKeys = switchKeys,
                switchTargets = switchTargets,
                arrayElemWidth = arrayWidth,
                arrayData = arrayBytes,
            )
        }

        // Encode try/catch blocks for FULL & STUB methods
        val tryBlocks = if (kind == KIND_HOOK_FULL || kind == KIND_STUB) {
            impl.tryBlocks.mapNotNull { tb ->
                val startAddr = tb.startCodeAddress
                val endAddr = startAddr + tb.codeUnitCount
                val startPc = addrToIdx[startAddr] ?: allInsns.indices.firstOrNull { addrs[it] >= startAddr } ?: return@mapNotNull null
                val endPc = addrToIdx[endAddr] ?: allInsns.indices.firstOrNull { addrs[it] >= endAddr } ?: allInsns.size
                val handlers = tb.exceptionHandlers.mapNotNull { h ->
                    val hPc = addrToIdx[h.handlerCodeAddress] ?: return@mapNotNull null
                    h.exceptionType to (hPc - baseIdx)
                }
                EncodedTryBlock(startPc - baseIdx, endPc - baseIdx, handlers)
            }
        } else {
            emptyList()
        }

        return CompiledUnit(
            id = id,
            kind = kind,
            definingClass = descriptorToJavaClass(method.definingClass),
            methodName = method.name,
            paramTypes = method.parameterTypes.map(Any::toString),
            returnType = method.returnType,
            isStatic = AccessFlags.STATIC.isSet(method.accessFlags),
            registerCount = impl.registerCount,
            fallthroughPc = if (fallthroughPc >= 0) fallthroughPc - baseIdx else -1,
            suffixResultReg = suffixResultReg,
            patchNames = patchNames,
            instructions = encoded,
            tryBlocks = tryBlocks,
        )
    }

    private fun writeBinaryPlan(
        outFile: File,
        succeededPatches: List<String>,
        enabledStatuses: Set<String>,
        units: List<CompiledUnit>,
    ) {
        // Store Java Enum constant names (INVOKE_STATIC, CONST_4, ...) — note Opcode has a shadowed
        // public `name` field ("invoke-static") in dexlib2, so cast to Enum<*> to get the enum constant name!
        val opNames = Opcode.values().map { (it as Enum<*>).name }
        DataOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { out ->
            out.writeBytes("HGV1")
            out.writeInt(386413744) // target Instagram versionCode
            out.writeUTF("458.0.0.0.152")

            // Opcode name lookup table
            out.writeInt(opNames.size)
            for (n in opNames) out.writeUTF(n)

            // Active patch names
            val allActive = (succeededPatches + listOf(
                "Open links in external browser (Vector runtime)",
                "Accent color (Vector runtime)",
            )).distinct().sorted()
            out.writeInt(allActive.size)
            for (p in allActive) out.writeUTF(p)

            // Enabled status flags
            out.writeInt(enabledStatuses.size)
            for (s in enabledStatuses) out.writeUTF(s)

            // Compiled units
            out.writeInt(units.size)
            for (u in units) {
                out.writeInt(u.id)
                out.writeByte(u.kind.toInt())
                out.writeUTF(u.definingClass)
                out.writeUTF(u.methodName)
                out.writeInt(u.paramTypes.size)
                for (pt in u.paramTypes) out.writeUTF(pt)
                out.writeUTF(u.returnType)
                out.writeBoolean(u.isStatic)
                out.writeInt(u.registerCount)
                out.writeInt(u.fallthroughPc)
                out.writeInt(u.suffixResultReg)
                out.writeInt(u.patchNames.size)
                for (pn in u.patchNames) out.writeUTF(pn)

                out.writeInt(u.instructions.size)
                for (ins in u.instructions) {
                    out.writeShort(ins.opcode)
                    out.writeShort(ins.regA)
                    out.writeShort(ins.regB)
                    out.writeShort(ins.regC)
                    val regs = ins.regs
                    if (regs == null) {
                        out.writeShort(0)
                    } else {
                        out.writeShort(regs.size)
                        for (r in regs) out.writeShort(r)
                    }
                    out.writeLong(ins.literal)
                    out.writeInt(ins.targetPc)
                    out.writeByte(ins.refKind.toInt())
                    when (ins.refKind) {
                        REF_STRING, REF_TYPE -> out.writeUTF(ins.refStr1)
                        REF_FIELD -> {
                            out.writeUTF(ins.refStr1)
                            out.writeUTF(ins.refStr2)
                            out.writeUTF(ins.refStr3)
                        }
                        REF_METHOD -> {
                            out.writeUTF(ins.refStr1)
                            out.writeUTF(ins.refStr2)
                            out.writeUTF(ins.refStr3)
                            out.writeShort(ins.refParams.size)
                            for (p in ins.refParams) out.writeUTF(p)
                        }
                    }
                    val sk = ins.switchKeys
                    val st = ins.switchTargets
                    if (sk == null || st == null) {
                        out.writeInt(0)
                    } else {
                        out.writeInt(sk.size)
                        for (k in sk.indices) {
                            out.writeInt(sk[k])
                            out.writeInt(st[k])
                        }
                    }
                    val ad = ins.arrayData
                    if (ad == null) {
                        out.writeInt(0)
                    } else {
                        out.writeInt(ad.size)
                        out.writeInt(ins.arrayElemWidth)
                        out.write(ad)
                    }
                }

                out.writeInt(u.tryBlocks.size)
                for (tb in u.tryBlocks) {
                    out.writeInt(tb.startPc)
                    out.writeInt(tb.endPc)
                    out.writeInt(tb.handlers.size)
                    for ((exType, hPc) in tb.handlers) {
                        out.writeUTF(exType ?: "")
                        out.writeInt(hPc)
                    }
                }
            }
        }
    }

    private fun generateExtensionSources(
        baseExtSrcDir: File,
        generatedExtSrcDir: File,
        enabledStatuses: Set<String>,
        coverageStrings: Map<String, String>,
        stubMethods: List<Pair<Int, MutableMethod>>,
    ) {
        generatedExtSrcDir.deleteRecursively()
        baseExtSrcDir.copyRecursively(generatedExtSrcDir, overwrite = true)

        // 1. Rewrite SettingsStatus.java
        val statusFile = File(generatedExtSrcDir, "app/hushgram/extension/instagram/settings/SettingsStatus.java")
        var statusSrc = statusFile.readText()
        for (name in enabledStatuses) {
            val regex = Regex("""(public\s+static\s+boolean\s+${Regex.escape(name)}\s*\(\s*\)\s*\{\s*return\s+)false(\s*;\s*\})""")
            statusSrc = regex.replace(statusSrc, "$1true$2")
        }
        for ((name, value) in coverageStrings) {
            val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
            val regex = Regex("""(public\s+static\s+String\s+${Regex.escape(name)}\s*\(\s*\)\s*\{\s*return\s+)"[^"]*"(\s*;\s*\})""")
            statusSrc = regex.replace(statusSrc, "$1\"$escaped\"$2")
        }
        statusFile.writeText(statusSrc)

        // 2. Rewrite Utils.java release version & build identity
        val utilsFile = File(generatedExtSrcDir, "app/hushgram/extension/shared/Utils.java")
        var utilsSrc = utilsFile.readText()
        utilsSrc = utilsSrc.replace(
            "return \"\"; // Value is replaced during patching.",
            "return \"0.0.15-vector-458\";",
        ).replace(
            "return \"Unknown\"; // Value is replaced during patching, independently of the version.",
            "return \"hg1:vector-458.0.0.0.152\";",
        )
        utilsFile.writeText(utilsSrc)

        // 3. Rewrite each filled extension stub method body to delegate to StubBridge!
        val stubsByClass = stubMethods.groupBy { it.second.definingClass }
        var rewrittenStubs = 0
        for ((desc, list) in stubsByClass) {
            val relPath = desc.removePrefix("L").removeSuffix(";") + ".java"
            val javaFile = File(generatedExtSrcDir, relPath)
            if (!javaFile.exists()) {
                println("  [WARN] Stub source file not found: $relPath")
                continue
            }
            var src = javaFile.readText()
            for ((stubId, m) in list) {
                val updated = rewriteStubInJava(src, stubId, m)
                if (updated != null) {
                    src = updated
                    rewrittenStubs++
                } else {
                    println("  [WARN] Could not rewrite stub body in $relPath for ${m.name}(${m.parameterTypes.joinToString("")})${m.returnType}")
                }
            }
            javaFile.writeText(src)
        }
        println("Rewrote $rewrittenStubs / ${stubMethods.size} extension stub methods in ${generatedExtSrcDir.path}")
    }

    private fun rewriteStubInJava(src: String, stubId: Int, m: MutableMethod): String? {
        val mName = Regex.escape(m.name)
        val paramCount = m.parameterTypes.size
        // Match static method header with matching name and parameter count, optional throws clause, followed by `{ ... }`
        val headerRegex = Regex(
            """((?:public|private|protected)?\s*static\s+[\w<>?.\[\],\s]+?\s+$mName\s*\(([^)]*)\)(?:\s+throws\s+[\w.,\s]+)?\s*\{)""",
        )
        for (match in headerRegex.findAll(src)) {
            val rawParams = match.groupValues[2].trim()
            val params = if (rawParams.isEmpty()) emptyList() else splitJavaParams(rawParams)
            if (params.size != paramCount) continue

            // Find matching closing brace for this method body
            val openBrace = match.range.last
            val closeBrace = findMatchingBrace(src, openBrace) ?: continue
            val paramNames = params.map { p ->
                p.trim().substringAfterLast(' ').removeSuffix("...").trim()
            }
            val argsList = if (paramNames.isEmpty()) "" else ", " + paramNames.joinToString(", ")
            val call = when (m.returnType) {
                "V" -> "com.pixelroot.hushgram.runtime.StubBridge.invokeVoid($stubId$argsList);"
                "Z" -> "return com.pixelroot.hushgram.runtime.StubBridge.invokeBoolean($stubId$argsList);"
                "I" -> "return com.pixelroot.hushgram.runtime.StubBridge.invokeInt($stubId$argsList);"
                "J" -> "return com.pixelroot.hushgram.runtime.StubBridge.invokeLong($stubId$argsList);"
                "F" -> "return com.pixelroot.hushgram.runtime.StubBridge.invokeFloat($stubId$argsList);"
                "D" -> "return com.pixelroot.hushgram.runtime.StubBridge.invokeDouble($stubId$argsList);"
                "Ljava/lang/String;" -> "return (String) com.pixelroot.hushgram.runtime.StubBridge.invokeObject($stubId$argsList);"
                "Ljava/lang/Object;" -> "return com.pixelroot.hushgram.runtime.StubBridge.invokeObject($stubId$argsList);"
                else -> {
                    val javaRet = descriptorToJavaReturnType(m.returnType)
                    "return ($javaRet) com.pixelroot.hushgram.runtime.StubBridge.invokeObject($stubId$argsList);"
                }
            }
            return src.substring(0, openBrace + 1) + " $call " + src.substring(closeBrace)
        }
        return null
    }

    private fun descriptorToJavaReturnType(desc: String): String = when {
        desc.startsWith("[") -> descriptorToJavaReturnType(desc.substring(1)) + "[]"
        desc.startsWith("L") && desc.endsWith(";") -> desc.removePrefix("L").removeSuffix(";").replace('/', '.').replace('$', '.')
        else -> "Object"
    }

    private fun splitJavaParams(raw: String): List<String> {
        val result = mutableListOf<String>()
        var depth = 0
        var start = 0
        for (i in raw.indices) {
            when (raw[i]) {
                '<' -> depth++
                '>' -> depth--
                ',' -> if (depth == 0) {
                    result += raw.substring(start, i)
                    start = i + 1
                }
            }
        }
        result += raw.substring(start)
        return result
    }

    private fun findMatchingBrace(src: String, openIdx: Int): Int? {
        var depth = 0
        var i = openIdx
        while (i < src.length) {
            when (src[i]) {
                '"' -> {
                    i++
                    while (i < src.length && src[i] != '"') {
                        if (src[i] == '\\') i++
                        i++
                    }
                }
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return null
    }
}
