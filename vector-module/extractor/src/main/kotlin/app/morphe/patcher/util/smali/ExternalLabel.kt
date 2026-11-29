package app.morphe.patcher.util.smali

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.builder.BuilderInstruction
import com.android.tools.smali.dexlib2.builder.Label
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction12x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction20bc
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction20t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21ih
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21lh
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21s
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22b
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22s
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction23x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction30t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction31c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction31i
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction31t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction32x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction3rc
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction51l
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction10t
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction10x
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction11n
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction11x
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction12x
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction20bc
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction20t
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction21c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction21ih
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction21lh
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction21s
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction21t
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction22b
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction22c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction22s
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction22t
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction22x
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction23x
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction30t
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction31c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction31i
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction31t
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction32x
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction51l
import com.android.tools.smali.dexlib2.writer.builder.DexBuilder
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.smali.smaliFlexLexer
import com.android.tools.smali.smali.smaliParser
import com.android.tools.smali.smali.smaliTreeWalker
import org.antlr.runtime.CommonTokenStream
import org.antlr.runtime.tree.CommonTreeNodeStream
import java.io.StringReader

data class ExternalLabel(val name: String, val instruction: Instruction)

object SmaliCompiler {
    private val OPCODES = Opcodes.forApi(33)
    private val LABEL_DEF_REGEX = Regex("""^\s*:([A-Za-z0-9_$-]+)\s*$""")

    private fun assembleSyntheticMethod(
        method: Method,
        regCount: Int,
        body: String,
    ): List<Instruction> {
        val isStatic = AccessFlags.STATIC.isSet(method.accessFlags)
        val accessStr = if (isStatic) "public static" else "public"
        val paramDesc = method.parameterTypes.joinToString("")
        val returnDesc = method.returnType

        val smaliText = buildString {
            append(".class public LSyntheticSmaliStub;\n")
            append(".super Ljava/lang/Object;\n")
            append(".method ").append(accessStr).append(" syntheticMethod(").append(paramDesc).append(")").append(returnDesc).append("\n")
            append("    .registers ").append(regCount).append("\n")
            append(body.trimEnd()).append("\n")
            append(".end method\n")
        }

        val lexer = smaliFlexLexer(StringReader(smaliText), 33)
        val tokens = CommonTokenStream(lexer)
        val parser = smaliParser(tokens)
        parser.setApiLevel(33)
        parser.setAllowOdex(false)
        val result = parser.smali_file()
        if (parser.numberOfSyntaxErrors > 0 || lexer.numberOfSyntaxErrors > 0) {
            throw IllegalArgumentException(
                "Smali syntax error in ${method.definingClass}->${method.name} (regs=$regCount):\n$smaliText",
            )
        }

        val treeStream = CommonTreeNodeStream(result.tree)
        treeStream.tokenStream = tokens
        val dexBuilder = DexBuilder(OPCODES)
        val walker = smaliTreeWalker(treeStream)
        walker.setApiLevel(33)
        walker.setDexBuilder(dexBuilder)
        walker.smali_file()
        if (walker.numberOfSyntaxErrors > 0) {
            throw IllegalArgumentException(
                "Smali tree walker error in ${method.definingClass}->${method.name}:\n$smaliText",
            )
        }

        val store = MemoryDataStore()
        dexBuilder.writeTo(store)
        val dexFile = DexBackedDexFile(OPCODES, store.data)
        val cls = dexFile.classes.first()
        val m = cls.methods.first()
        return m.implementation!!.instructions.toList()
    }

    fun addInstructions(
        method: Method,
        impl: MutableMethodImplementation,
        index: Int,
        smaliSnippet: String,
        externalLabels: List<ExternalLabel>,
    ) {
        val regCount = impl.registerCount
        val definedLabels = smaliSnippet.lines().mapNotNull { line ->
            LABEL_DEF_REGEX.matchEntire(line)?.groupValues?.get(1)
        }.toSet()
        val externalNeeded = externalLabels.map { it.name }.distinct().filter { it !in definedLabels }

        val fullBody = buildString {
            append(smaliSnippet.trimEnd()).append("\n")
            if (externalNeeded.isNotEmpty()) {
                append("    :___end_of_snippet___\n")
                append("    nop\n")
                for (ext in externalNeeded) {
                    append("    :").append(ext).append("\n")
                    append("    nop\n")
                }
            }
        }

        val allInsns = assembleSyntheticMethod(method, regCount, fullBody)
        val realCount = if (externalNeeded.isEmpty()) allInsns.size else allInsns.size - 1 - externalNeeded.size
        val realInsns = allInsns.subList(0, realCount)

        // Compute code-unit addresses for every instruction in allInsns
        val addrs = IntArray(allInsns.size)
        var offset = 0
        for (i in allInsns.indices) {
            addrs[i] = offset
            offset += allInsns[i].codeUnits
        }

        val addrToLocalIdx = HashMap<Int, Int>(realCount * 2)
        for (i in 0 until realCount) {
            addrToLocalIdx[addrs[i]] = i
        }
        val addrToExternalName = HashMap<Int, String>()
        for (i in externalNeeded.indices) {
            addrToExternalName[addrs[realCount + 1 + i]] = externalNeeded[i]
        }

        // Pre-resolve external label targets to Labels in `impl` BEFORE shifting indices
        val resolvedExtLabels = HashMap<String, Label>()
        for (ext in externalLabels) {
            val targetIdx = impl.instructions.indexOfFirst { it === ext.instruction }
            if (targetIdx < 0) {
                throw IllegalArgumentException(
                    "ExternalLabel '${ext.name}' instruction not found in ${method.definingClass}->${method.name}",
                )
            }
            resolvedExtLabels[ext.name] = impl.newLabelForIndex(targetIdx)
        }

        val endSentinelAddr = if (externalNeeded.isNotEmpty()) addrs[realCount] else -1
        val labelAfterInsertion: Label? = if (index < impl.instructions.size) impl.newLabelForIndex(index) else null

        for (i in 0 until realCount) {
            impl.addInstruction(index + i, BuilderInstruction10x(Opcode.NOP))
        }

        val localLabels = HashMap<Int, Label>()
        fun labelForSyntheticAddr(targetAddr: Int): Label {
            addrToExternalName[targetAddr]?.let { extName ->
                return resolvedExtLabels.getValue(extName)
            }
            if (targetAddr == endSentinelAddr && labelAfterInsertion != null) {
                return labelAfterInsertion
            }
            val localIdx = addrToLocalIdx[targetAddr]
                ?: throw IllegalStateException(
                    "Unresolved branch target addr=$targetAddr in snippet for ${method.definingClass}->${method.name}:\n$smaliSnippet",
                )
            return localLabels.getOrPut(localIdx) { impl.newLabelForIndex(index + localIdx) }
        }

        for (i in 0 until realCount) {
            val src = realInsns[i]
            val baseAddr = addrs[i]
            val cloned = cloneInstruction(src, baseAddr) { targetAddr -> labelForSyntheticAddr(targetAddr) }
            impl.replaceInstruction(index + i, cloned)
        }
    }

    fun replaceInstruction(
        method: Method,
        impl: MutableMethodImplementation,
        index: Int,
        smaliInstruction: String,
    ) {
        val insns = assembleSyntheticMethod(method, impl.registerCount, smaliInstruction)
        val insn = insns.single()
        val cloned = cloneInstruction(insn, 0) {
            throw IllegalStateException("Branch in single replaceInstruction: $smaliInstruction")
        }
        impl.replaceInstruction(index, cloned)
    }

    fun cloneInstruction(
        src: Instruction,
        baseAddr: Int = 0,
        resolveTarget: (Int) -> Label,
    ): BuilderInstruction {
        val op = src.opcode
        return when (src) {
            is Instruction10t -> BuilderInstruction10t(op, resolveTarget(baseAddr + src.codeOffset))
            is Instruction10x -> BuilderInstruction10x(op)
            is Instruction11n -> BuilderInstruction11n(op, src.registerA, src.narrowLiteral)
            is Instruction11x -> BuilderInstruction11x(op, src.registerA)
            is Instruction12x -> BuilderInstruction12x(op, src.registerA, src.registerB)
            is Instruction20bc -> BuilderInstruction20bc(op, src.verificationError, src.reference)
            is Instruction20t -> BuilderInstruction20t(op, resolveTarget(baseAddr + src.codeOffset))
            is Instruction21c -> BuilderInstruction21c(op, src.registerA, src.reference)
            is Instruction21ih -> BuilderInstruction21ih(op, src.registerA, src.narrowLiteral)
            is Instruction21lh -> BuilderInstruction21lh(op, src.registerA, src.wideLiteral)
            is Instruction21s -> BuilderInstruction21s(op, src.registerA, src.narrowLiteral)
            is Instruction21t -> BuilderInstruction21t(op, src.registerA, resolveTarget(baseAddr + src.codeOffset))
            is Instruction22b -> BuilderInstruction22b(op, src.registerA, src.registerB, src.narrowLiteral)
            is Instruction22c -> BuilderInstruction22c(op, src.registerA, src.registerB, src.reference)
            is Instruction22s -> BuilderInstruction22s(op, src.registerA, src.registerB, src.narrowLiteral)
            is Instruction22t -> BuilderInstruction22t(op, src.registerA, src.registerB, resolveTarget(baseAddr + src.codeOffset))
            is Instruction22x -> BuilderInstruction22x(op, src.registerA, src.registerB)
            is Instruction23x -> BuilderInstruction23x(op, src.registerA, src.registerB, src.registerC)
            is Instruction30t -> BuilderInstruction30t(op, resolveTarget(baseAddr + src.codeOffset))
            is Instruction31c -> BuilderInstruction31c(op, src.registerA, src.reference)
            is Instruction31i -> BuilderInstruction31i(op, src.registerA, src.narrowLiteral)
            is Instruction31t -> BuilderInstruction31t(op, src.registerA, resolveTarget(baseAddr + src.codeOffset))
            is Instruction32x -> BuilderInstruction32x(op, src.registerA, src.registerB)
            is Instruction35c -> BuilderInstruction35c(
                op, src.registerCount, src.registerC, src.registerD, src.registerE, src.registerF, src.registerG, src.reference,
            )
            is Instruction3rc -> BuilderInstruction3rc(
                op, src.startRegister, src.registerCount, src.reference,
            )
            is Instruction51l -> BuilderInstruction51l(op, src.registerA, src.wideLiteral)
            else -> throw UnsupportedOperationException("Unsupported instruction format: ${src::class.java.name} ($op)")
        }
    }
}
