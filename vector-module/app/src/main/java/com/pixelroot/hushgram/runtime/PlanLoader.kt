package com.pixelroot.hushgram.runtime

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

data class VmInsn(
    val opName: String,
    val regA: Int,
    val regB: Int,
    val regC: Int,
    val regs: IntArray?,
    val literal: Long,
    val targetPc: Int,
    val refKind: Byte,
    val refStr1: String,
    val refStr2: String,
    val refStr3: String,
    val refParams: Array<String>,
    val switchKeys: IntArray?,
    val switchTargets: IntArray?,
    val arrayElemWidth: Int,
    val arrayData: ByteArray?,
)

data class VmTryBlock(
    val startPc: Int,
    val endPc: Int,
    val handlerTypes: Array<String>, // empty string == catch-all
    val handlerPcs: IntArray,
)

data class CompiledUnit(
    val id: Int,
    val kind: Byte,
    val definingClass: String,
    val methodName: String,
    val paramTypes: Array<String>,
    val returnType: String,
    val isStatic: Boolean,
    val registerCount: Int,
    val fallthroughPc: Int,
    val suffixResultReg: Int,
    val patchNames: Array<String>,
    val instructions: Array<VmInsn>,
    val tryBlocks: Array<VmTryBlock>,
) {
    val signature: String
        get() = "$definingClass.$methodName(${paramTypes.joinToString("")})$returnType"
}

data class HushGramPlan(
    val targetVersionCode: Int,
    val targetVersionName: String,
    val activePatches: List<String>,
    val enabledStatuses: Set<String>,
    val units: List<CompiledUnit>,
) {
    val unitsById: Array<CompiledUnit> = units.toTypedArray()

    companion object {
        const val KIND_STUB: Byte = 0
        const val KIND_HOOK_PREFIX: Byte = 1
        const val KIND_HOOK_SUFFIX: Byte = 2
        const val KIND_HOOK_FULL: Byte = 3

        const val REF_NONE: Byte = 0
        const val REF_STRING: Byte = 1
        const val REF_TYPE: Byte = 2
        const val REF_FIELD: Byte = 3
        const val REF_METHOD: Byte = 4

        const val ASSET_NAME = "hushgram_plan.bin"

        fun loadFromApk(apkPath: String): HushGramPlan {
            ZipFile(File(apkPath)).use { zip ->
                val entry = zip.getEntry("assets/$ASSET_NAME")
                    ?: error("Missing assets/$ASSET_NAME in module APK: $apkPath")
                zip.getInputStream(entry).use { stream ->
                    return load(stream)
                }
            }
        }

        fun load(input: InputStream): HushGramPlan {
            DataInputStream(BufferedInputStream(input, 32 * 1024)).use { din ->
                val magic = ByteArray(4)
                din.readFully(magic)
                require(String(magic, Charsets.US_ASCII) == "HGV1") {
                    "Invalid plan magic: ${String(magic, Charsets.US_ASCII)}"
                }
                val targetVersionCode = din.readInt()
                val targetVersionName = din.readUTF()

                val opCount = din.readInt()
                val opNames = Array(opCount) {
                    din.readUTF().uppercase().replace('-', '_').replace('/', '_')
                }

                val patchCount = din.readInt()
                val activePatches = ArrayList<String>(patchCount)
                repeat(patchCount) { activePatches += din.readUTF() }

                val statusCount = din.readInt()
                val enabledStatuses = LinkedHashSet<String>(statusCount * 2)
                repeat(statusCount) { enabledStatuses += din.readUTF() }

                val unitCount = din.readInt()
                val units = ArrayList<CompiledUnit>(unitCount)
                repeat(unitCount) {
                    val id = din.readInt()
                    val kind = din.readByte()
                    val definingClass = din.readUTF()
                    val methodName = din.readUTF()
                    val pCount = din.readInt()
                    val paramTypes = Array(pCount) { din.readUTF() }
                    val returnType = din.readUTF()
                    val isStatic = din.readBoolean()
                    val registerCount = din.readInt()
                    val fallthroughPc = din.readInt()
                    val suffixResultReg = din.readInt()
                    val pnCount = din.readInt()
                    val patchNames = Array(pnCount) { din.readUTF() }

                    val insnCount = din.readInt()
                    val insns = Array(insnCount) {
                        val opOrd = din.readUnsignedShort()
                        val opName = if (opOrd in opNames.indices) opNames[opOrd] else "NOP"
                        val regA = din.readUnsignedShort()
                        val regB = din.readUnsignedShort()
                        val regC = din.readUnsignedShort()
                        val rLen = din.readUnsignedShort()
                        val regs = if (rLen == 0) null else IntArray(rLen) { din.readUnsignedShort() }
                        val literal = din.readLong()
                        val targetPc = din.readInt()
                        val refKind = din.readByte()
                        var ref1 = ""
                        var ref2 = ""
                        var ref3 = ""
                        var refParams = emptyArray<String>()
                        when (refKind) {
                            REF_STRING, REF_TYPE -> ref1 = din.readUTF()
                            REF_FIELD -> {
                                ref1 = din.readUTF()
                                ref2 = din.readUTF()
                                ref3 = din.readUTF()
                            }
                            REF_METHOD -> {
                                ref1 = din.readUTF()
                                ref2 = din.readUTF()
                                ref3 = din.readUTF()
                                val rpLen = din.readUnsignedShort()
                                refParams = Array(rpLen) { din.readUTF() }
                            }
                        }
                        val swLen = din.readInt()
                        var swKeys: IntArray? = null
                        var swTargets: IntArray? = null
                        if (swLen > 0) {
                            swKeys = IntArray(swLen)
                            swTargets = IntArray(swLen)
                            for (k in 0 until swLen) {
                                swKeys[k] = din.readInt()
                                swTargets[k] = din.readInt()
                            }
                        }
                        val arrLen = din.readInt()
                        var arrWidth = 0
                        var arrData: ByteArray? = null
                        if (arrLen > 0) {
                            arrWidth = din.readInt()
                            arrData = ByteArray(arrLen)
                            din.readFully(arrData)
                        }
                        VmInsn(
                            opName = opName,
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
                            switchKeys = swKeys,
                            switchTargets = swTargets,
                            arrayElemWidth = arrWidth,
                            arrayData = arrData,
                        )
                    }

                    val tbCount = din.readInt()
                    val tryBlocks = Array(tbCount) {
                        val startPc = din.readInt()
                        val endPc = din.readInt()
                        val hCount = din.readInt()
                        val hTypes = Array(hCount) { "" }
                        val hPcs = IntArray(hCount)
                        for (h in 0 until hCount) {
                            hTypes[h] = din.readUTF()
                            hPcs[h] = din.readInt()
                        }
                        VmTryBlock(startPc, endPc, hTypes, hPcs)
                    }

                    units += CompiledUnit(
                        id = id,
                        kind = kind,
                        definingClass = definingClass,
                        methodName = methodName,
                        paramTypes = paramTypes,
                        returnType = returnType,
                        isStatic = isStatic,
                        registerCount = registerCount,
                        fallthroughPc = fallthroughPc,
                        suffixResultReg = suffixResultReg,
                        patchNames = patchNames,
                        instructions = insns,
                        tryBlocks = tryBlocks,
                    )
                }

                return HushGramPlan(
                    targetVersionCode = targetVersionCode,
                    targetVersionName = targetVersionName,
                    activePatches = activePatches,
                    enabledStatuses = enabledStatuses,
                    units = units,
                )
            }
        }
    }
}
