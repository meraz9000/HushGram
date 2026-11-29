package app.morphe.patcher

import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

enum class StringComparisonType {
    EQUALS,
    CONTAINS,
    STARTS_WITH,
    ENDS_WITH,
}

enum class InstructionLocation {
    MatchAfterImmediately,
    MatchAfterWithin,
    MatchAfterRange,
    MatchFirst,
}

interface InstructionFilter {
    fun matches(enclosingMethod: Method, instruction: Instruction): Boolean
}

class StringFilter(
    val string: String,
    val comparison: StringComparisonType = StringComparisonType.EQUALS,
) : InstructionFilter {
    override fun matches(enclosingMethod: Method, instruction: Instruction): Boolean {
        val ref = (instruction as? ReferenceInstruction)?.reference as? StringReference ?: return false
        return when (comparison) {
            StringComparisonType.EQUALS -> ref.string == string
            StringComparisonType.CONTAINS -> ref.string.contains(string)
            StringComparisonType.STARTS_WITH -> ref.string.startsWith(string)
            StringComparisonType.ENDS_WITH -> ref.string.endsWith(string)
        }
    }
}

class LiteralFilter(val value: Long) : InstructionFilter {
    override fun matches(enclosingMethod: Method, instruction: Instruction): Boolean =
        (instruction as? WideLiteralInstruction)?.wideLiteral == value
}

class MethodCallFilter(
    val definingClass: String? = null,
    val name: String? = null,
    val parameters: List<String>? = null,
    val returnType: String? = null,
    val opcode: Opcode? = null,
) : InstructionFilter {
    override fun matches(enclosingMethod: Method, instruction: Instruction): Boolean {
        if (opcode != null && instruction.opcode != opcode) return false
        val ref = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: return false
        if (definingClass != null && ref.definingClass != definingClass) return false
        if (name != null && ref.name != name) return false
        if (returnType != null && ref.returnType != returnType) return false
        if (parameters != null && ref.parameterTypes.map(Any::toString) != parameters) return false
        return true
    }
}

class FieldAccessFilter(
    val definingClass: String? = null,
    val name: String? = null,
    val type: String? = null,
    val opcode: Opcode? = null,
    val opcodes: Set<Opcode>? = null,
) : InstructionFilter {
    override fun matches(enclosingMethod: Method, instruction: Instruction): Boolean {
        if (opcode != null && instruction.opcode != opcode) return false
        if (opcodes != null && instruction.opcode !in opcodes) return false
        val ref = (instruction as? ReferenceInstruction)?.reference as? FieldReference ?: return false
        if (definingClass != null && ref.definingClass != definingClass) return false
        if (name != null && ref.name != name) return false
        if (type != null && ref.type != type) return false
        return true
    }
}

class NewInstanceFilter(val type: String) : InstructionFilter {
    override fun matches(enclosingMethod: Method, instruction: Instruction): Boolean {
        if (instruction.opcode != Opcode.NEW_INSTANCE) return false
        val ref = (instruction as? ReferenceInstruction)?.reference as? TypeReference ?: return false
        return ref.type == type
    }
}

class OpcodeFilter(val opcode: Opcode) : InstructionFilter {
    override fun matches(enclosingMethod: Method, instruction: Instruction): Boolean =
        instruction.opcode == opcode
}

fun string(
    string: String,
    comparison: StringComparisonType = StringComparisonType.EQUALS,
    location: Any? = null,
): InstructionFilter = StringFilter(string, comparison)

fun literal(
    literal: Long,
    location: Any? = null,
): InstructionFilter = LiteralFilter(literal)

fun literal(
    literalSupplier: () -> Long,
    location: Any? = null,
): InstructionFilter = LiteralFilter(literalSupplier())

fun methodCall(
    definingClass: String? = null,
    name: String? = null,
    parameters: List<String>? = null,
    returnType: String? = null,
    opcode: Opcode? = null,
    location: Any? = null,
): InstructionFilter = MethodCallFilter(definingClass, name, parameters, returnType, opcode)

fun fieldAccess(
    definingClass: String? = null,
    name: String? = null,
    type: String? = null,
    opcode: Opcode? = null,
    opcodes: Set<Opcode>? = null,
    location: Any? = null,
): InstructionFilter = FieldAccessFilter(definingClass, name, type, opcode, opcodes)

fun newInstance(
    type: String,
    location: Any? = null,
): InstructionFilter = NewInstanceFilter(type)

data class InstructionMatch(
    val index: Int,
    val instruction: Instruction,
)

class Match(
    private val context: BytecodePatchContext,
    val originalClassDef: ClassDef,
    val originalMethod: Method,
    val instructionMatches: List<InstructionMatch>,
) {
    val classDef: MutableClass
        get() = context.mutableClassDefBy(originalClassDef.type)

    val method: MutableMethod
        get() = classDef.methods.first {
            it.name == originalMethod.name &&
                it.returnType == originalMethod.returnType &&
                it.parameterTypes == originalMethod.parameterTypes.map(Any::toString)
        }
}

open class Fingerprint(
    val accessFlags: List<AccessFlags>? = null,
    val returnType: String? = null,
    val parameters: List<String>? = null,
    val definingClass: String? = null,
    val name: String? = null,
    val strings: List<String>? = null,
    val opcodes: List<Opcode?>? = null,
    val filters: List<InstructionFilter>? = null,
    val custom: ((Method, ClassDef) -> Boolean)? = null,
) {
    context(context: BytecodePatchContext)
    val method: MutableMethod
        get() = match().method

    context(context: BytecodePatchContext)
    val methodOrNull: MutableMethod?
        get() = matchOrNull()?.method

    context(context: BytecodePatchContext)
    val originalMethod: Method
        get() = match().originalMethod

    context(context: BytecodePatchContext)
    val classDef: MutableClass
        get() = match().classDef

    context(context: BytecodePatchContext)
    val originalClassDef: ClassDef
        get() = match().originalClassDef

    context(context: BytecodePatchContext)
    fun match(): Match = matchOrNull() ?: throw PatchException("Failed to match fingerprint: $this")

    context(context: BytecodePatchContext)
    fun matchOrNull(): Match? = matchAllOrNull()?.firstOrNull()

    context(context: BytecodePatchContext)
    fun matchAllOrNull(): List<Match>? {
        val candidates = context.candidateClassesFor(this)
        val matches = mutableListOf<Match>()
        for (cls in candidates) {
            if (definingClass != null && !matchesClassName(cls.type, definingClass)) continue
            for (m in cls.methods) {
                val matchedInsns = matchesMethod(m, cls) ?: continue
                matches += Match(context, cls, m, matchedInsns)
            }
        }
        return matches.ifEmpty { null }
    }

    private fun matchesClassName(actual: String, expected: String): Boolean {
        if (actual == expected) return true
        if (!expected.startsWith("L") && actual.endsWith(expected)) return true
        return false
    }

    private fun matchesMethod(m: Method, cls: ClassDef): List<InstructionMatch>? {
        if (name != null && m.name != name) return null
        if (returnType != null && !matchesType(m.returnType, returnType)) return null
        if (accessFlags != null) {
            for (flag in accessFlags) {
                if (!flag.isSet(m.accessFlags)) return null
            }
        }
        if (parameters != null) {
            val actualParams = m.parameterTypes
            if (actualParams.size != parameters.size) return null
            for (i in parameters.indices) {
                if (!matchesType(actualParams[i].toString(), parameters[i])) return null
            }
        }

        val insns = m.implementation?.instructions?.toList()
        if (strings != null && strings.isNotEmpty()) {
            if (insns == null) return null
            val methodStrings = HashSet<String>()
            for (insn in insns) {
                val s = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string
                if (s != null) methodStrings += s
            }
            for (req in strings) {
                if (!methodStrings.any { it == req || it.contains(req) }) return null
            }
        }

        if (opcodes != null && opcodes.isNotEmpty()) {
            if (insns == null || insns.size < opcodes.size) return null
            var foundSeq = false
            outer@ for (start in 0..(insns.size - opcodes.size)) {
                for (j in opcodes.indices) {
                    val expectedOp = opcodes[j]
                    if (expectedOp != null && insns[start + j].opcode != expectedOp) continue@outer
                }
                foundSeq = true
                break
            }
            if (!foundSeq) return null
        }

        val filterMatches = mutableListOf<InstructionMatch>()
        if (filters != null && filters.isNotEmpty()) {
            if (insns == null) return null
            var searchStart = 0
            for (filter in filters) {
                var foundIdx = -1
                for (i in searchStart until insns.size) {
                    if (filter.matches(m, insns[i])) {
                        foundIdx = i
                        break
                    }
                }
                if (foundIdx < 0) return null
                filterMatches += InstructionMatch(foundIdx, insns[foundIdx])
                searchStart = foundIdx + 1
            }
        }

        if (custom != null && !custom.invoke(m, cls)) return null
        return filterMatches
    }

    private fun matchesType(actual: String, expected: String): Boolean {
        if (expected == actual) return true
        if (expected.length == 1) return actual.startsWith(expected)
        if (!expected.startsWith("L") && !expected.startsWith("[") && actual.endsWith(expected)) return true
        return false
    }
}
