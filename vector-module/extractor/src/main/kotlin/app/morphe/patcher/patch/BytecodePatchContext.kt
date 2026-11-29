package app.morphe.patcher.patch

import app.morphe.patcher.FieldAccessFilter
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.LiteralFilter
import app.morphe.patcher.MethodCallFilter
import app.morphe.patcher.NewInstanceFilter
import app.morphe.patcher.StringComparisonType
import app.morphe.patcher.StringFilter
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

/**
 * High-speed indexed BytecodePatchContext over Instagram's 31 DEX files + HushGram's extension DEX.
 */
class BytecodePatchContext(
    initialClasses: List<ClassDef>,
    val packageMetadata: PackageMetadata = PackageMetadata(),
) {
    private val classOrder = ArrayList<String>(initialClasses.size)
    private val classMap = LinkedHashMap<String, ClassDef>(initialClasses.size * 2)
    val mutableClasses = LinkedHashMap<String, MutableClass>()

    // Fast inverted indices built once at load time (~2 seconds for 200k classes!)
    private val stringToClasses = HashMap<String, MutableList<String>>(250_000)
    private val classesWithStringsList = ArrayList<String>(100_000)
    private val literalToClasses = HashMap<Long, MutableList<String>>(100_000)
    private val methodOwnerToClasses = HashMap<String, MutableList<String>>(100_000)
    private val methodNameKeyToClasses = HashMap<String, MutableList<String>>(100_000)
    private val fieldOwnerToClasses = HashMap<String, MutableList<String>>(100_000)
    private val newInstanceTypeToClasses = HashMap<String, MutableList<String>>(100_000)

    init {
        for (cls in initialClasses) {
            addAndIndexClass(cls)
        }
    }

    fun addAndIndexClass(cls: ClassDef) {
        val type = cls.type
        if (!classMap.containsKey(type)) {
            classOrder += type
        }
        classMap[type] = cls

        var hasString = false
        val seenStrings = HashSet<String>()
        val seenLiterals = HashSet<Long>()
        val seenMethodOwners = HashSet<String>()
        val seenMethodKeys = HashSet<String>()
        val seenFieldOwners = HashSet<String>()
        val seenNewTypes = HashSet<String>()

        for (method in cls.methods) {
            val insns = method.implementation?.instructions ?: continue
            for (insn in insns) {
                if (insn is ReferenceInstruction) {
                    when (val ref = insn.reference) {
                        is StringReference -> {
                            hasString = true
                            if (seenStrings.add(ref.string)) {
                                stringToClasses.getOrPut(ref.string) { ArrayList(2) } += type
                            }
                        }
                        is MethodReference -> {
                            if (seenMethodOwners.add(ref.definingClass)) {
                                methodOwnerToClasses.getOrPut(ref.definingClass) { ArrayList(2) } += type
                            }
                            val key = "${ref.definingClass}->${ref.name}"
                            if (seenMethodKeys.add(key)) {
                                methodNameKeyToClasses.getOrPut(key) { ArrayList(2) } += type
                            }
                        }
                        is FieldReference -> {
                            if (seenFieldOwners.add(ref.definingClass)) {
                                fieldOwnerToClasses.getOrPut(ref.definingClass) { ArrayList(2) } += type
                            }
                        }
                        is TypeReference -> {
                            if (insn.opcode == Opcode.NEW_INSTANCE && seenNewTypes.add(ref.type)) {
                                newInstanceTypeToClasses.getOrPut(ref.type) { ArrayList(2) } += type
                            }
                        }
                    }
                }
                if (insn is WideLiteralInstruction) {
                    val lit = insn.wideLiteral
                    if (seenLiterals.add(lit)) {
                        literalToClasses.getOrPut(lit) { ArrayList(2) } += type
                    }
                }
            }
        }
        if (hasString) {
            classesWithStringsList += type
        }
    }

    val classes: Collection<ClassDef>
        get() = classOrder.map { currentClass(it) }

    private fun currentClass(type: String): ClassDef =
        mutableClasses[type] ?: classMap.getValue(type)

    fun classDefBy(type: String): ClassDef =
        mutableClasses[type] ?: classMap[type] ?: throw PatchException("Class not found: $type")

    fun classDefByOrNull(type: String): ClassDef? =
        mutableClasses[type] ?: classMap[type]

    fun mutableClassDefBy(type: String): MutableClass =
        mutableClasses.getOrPut(type) {
            val base = classMap[type] ?: throw PatchException("Class not found: $type")
            MutableClass(base)
        }

    fun mutableClassDefBy(classDef: ClassDef): MutableClass = mutableClassDefBy(classDef.type)

    fun mutableClassDefByOrNull(type: String): MutableClass? {
        mutableClasses[type]?.let { return it }
        val base = classMap[type] ?: return null
        return MutableClass(base).also { mutableClasses[type] = it }
    }

    fun classDefForEach(action: (ClassDef) -> Unit) {
        for (type in classOrder) {
            action(currentClass(type))
        }
    }

    fun getAllClassesWithStrings(): List<ClassDef> =
        classesWithStringsList.map { currentClass(it) }

    fun classDefByStrings(
        string: String,
        comparison: StringComparisonType = StringComparisonType.EQUALS,
    ): List<ClassDef> {
        val types = when (comparison) {
            StringComparisonType.EQUALS -> stringToClasses[string].orEmpty()
            StringComparisonType.STARTS_WITH -> {
                val res = LinkedHashSet<String>()
                for ((k, v) in stringToClasses) {
                    if (k.startsWith(string)) res.addAll(v)
                }
                res.toList()
            }
            StringComparisonType.ENDS_WITH -> {
                val res = LinkedHashSet<String>()
                for ((k, v) in stringToClasses) {
                    if (k.endsWith(string)) res.addAll(v)
                }
                res.toList()
            }
            StringComparisonType.CONTAINS -> {
                val res = LinkedHashSet<String>()
                for ((k, v) in stringToClasses) {
                    if (k.contains(string)) res.addAll(v)
                }
                res.toList()
            }
        }
        return types.map { currentClass(it) }
    }

    fun candidateClassesFor(fp: Fingerprint): List<ClassDef> {
        // Fast path 1: exact definingClass
        val dc = fp.definingClass
        if (dc != null && dc.startsWith("L") && dc.endsWith(";")) {
            val cls = classDefByOrNull(dc) ?: return emptyList()
            return listOf(cls)
        }

        // Collect all narrow inverted-index sets and intersect starting from the smallest!
        val indexSets = mutableListOf<List<String>>()

        fp.strings?.forEach { s ->
            // Fingerprint.strings matches EQUALS or CONTAINS in Morphe; try exact first? No, collect contains!
            val exact = stringToClasses[s]
            if (exact != null) {
                // Note: Morphe Fingerprint.strings uses CONTAINS, so check if any other string contains s
                val hits = LinkedHashSet<String>(exact)
                for ((k, v) in stringToClasses) {
                    if (k !== s && k.contains(s)) hits.addAll(v)
                }
                indexSets += hits.toList()
            } else {
                val hits = LinkedHashSet<String>()
                for ((k, v) in stringToClasses) {
                    if (k.contains(s)) hits.addAll(v)
                }
                indexSets += hits.toList()
            }
        }

        fp.filters?.forEach { filter ->
            when (filter) {
                is StringFilter -> {
                    val types = when (filter.comparison) {
                        StringComparisonType.EQUALS -> stringToClasses[filter.string].orEmpty()
                        StringComparisonType.STARTS_WITH -> stringToClasses.entries.filter { it.key.startsWith(filter.string) }.flatMap { it.value }.distinct()
                        StringComparisonType.ENDS_WITH -> stringToClasses.entries.filter { it.key.endsWith(filter.string) }.flatMap { it.value }.distinct()
                        StringComparisonType.CONTAINS -> stringToClasses.entries.filter { it.key.contains(filter.string) }.flatMap { it.value }.distinct()
                    }
                    indexSets += types
                }
                is LiteralFilter -> {
                    indexSets += literalToClasses[filter.value].orEmpty()
                }
                is MethodCallFilter -> {
                    if (filter.definingClass != null && filter.name != null) {
                        indexSets += methodNameKeyToClasses["${filter.definingClass}->${filter.name}"].orEmpty()
                    } else if (filter.definingClass != null) {
                        indexSets += methodOwnerToClasses[filter.definingClass].orEmpty()
                    }
                }
                is FieldAccessFilter -> {
                    if (filter.definingClass != null) {
                        indexSets += fieldOwnerToClasses[filter.definingClass].orEmpty()
                    }
                }
                is NewInstanceFilter -> {
                    indexSets += newInstanceTypeToClasses[filter.type].orEmpty()
                }
            }
        }

        if (indexSets.isEmpty()) {
            return if (dc != null) {
                classOrder.filter { it.endsWith(dc) }.map { currentClass(it) }
            } else {
                classOrder.map { currentClass(it) }
            }
        }

        val smallest = indexSets.minBy { it.size }
        if (smallest.isEmpty()) return emptyList()
        val otherSets = indexSets.filter { it !== smallest }.map { it.toHashSet() }
        // Also always include any mutable classes (since patches may have added instructions)
        val resultTypes = LinkedHashSet<String>()
        for (t in smallest) {
            if (otherSets.all { t in it }) {
                resultTypes += t
            }
        }
        for (t in mutableClasses.keys) {
            resultTypes += t
        }
        return resultTypes.map { currentClass(it) }
    }
}
