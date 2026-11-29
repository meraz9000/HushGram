package com.pixelroot.hushgram.runtime

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Array as JArray
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Compact, reflection-cached Dalvik bytecode executor for executing Morphe-patched method prefixes,
 * suffixes, full mid-method patches, and extension stubs directly inside Instagram's process under
 * Vector (`libxposed` API 101/102).
 *
 * Uses [XposedInterface.getInvoker] + `invokeSpecial` for non-virtual `invoke-super` and private
 * `invoke-direct` calls, and bridges seamlessly between Instagram's ClassLoader and the module's
 * ClassLoader (where `app.hushgram.extension.*` lives).
 */
class DalvikVm(
    private val xposed: XposedInterface,
    private val appClassLoader: ClassLoader,
    private val moduleClassLoader: ClassLoader,
) {
    sealed class PrefixOutcome {
        data class EarlyReturn(val value: Any?) : PrefixOutcome()
        data class Fallthrough(val updatedArgs: Array<Any?>) : PrefixOutcome()
    }

    private class UninitializedInstance(val clazz: Class<*>)

    private val classCache = ConcurrentHashMap<String, Class<*>>()
    private val fieldCache = ConcurrentHashMap<String, Field>()
    private val methodCache = ConcurrentHashMap<String, Method>()
    private val ctorCache = ConcurrentHashMap<String, Constructor<*>>()

    private val unsafeInstance: Any? by lazy {
        runCatching {
            val uc = Class.forName("sun.misc.Unsafe")
            val f = uc.getDeclaredField("theUnsafe")
            f.isAccessible = true
            f.get(null)
        }.getOrNull()
    }

    private val allocateInstanceMethod: Method? by lazy {
        runCatching {
            unsafeInstance?.javaClass?.getMethod("allocateInstance", Class::class.java)
        }.getOrNull()
    }

    private fun allocateUninitialized(clazz: Class<*>): Any {
        val u = unsafeInstance
        val alloc = allocateInstanceMethod
        if (u != null && alloc != null) {
            return alloc.invoke(u, clazz)!!
        }
        val noArg = clazz.getDeclaredConstructor()
        noArg.isAccessible = true
        return noArg.newInstance()
    }

    fun resolveClass(descriptor: String): Class<*> {
        classCache[descriptor]?.let { return it }
        val resolved = when (descriptor) {
            "V" -> Void.TYPE
            "Z" -> java.lang.Boolean.TYPE
            "B" -> java.lang.Byte.TYPE
            "S" -> java.lang.Short.TYPE
            "C" -> Character.TYPE
            "I" -> Integer.TYPE
            "J" -> java.lang.Long.TYPE
            "F" -> java.lang.Float.TYPE
            "D" -> java.lang.Double.TYPE
            else -> {
                if (descriptor.startsWith("[")) {
                    val elem = resolveClass(descriptor.substring(1))
                    JArray.newInstance(elem, 0)::class.java
                } else {
                    val name = descriptor.removePrefix("L").removeSuffix(";").replace('/', '.')
                    if (name.startsWith("app.hushgram.extension.") || name.startsWith("com.pixelroot.hushgram.")) {
                        Class.forName(name, false, moduleClassLoader)
                    } else {
                        try {
                            Class.forName(name, false, appClassLoader)
                        } catch (_: ClassNotFoundException) {
                            Class.forName(name, false, moduleClassLoader)
                        }
                    }
                }
            }
        }
        classCache[descriptor] = resolved
        return resolved
    }

    fun resolveField(ownerDesc: String, name: String): Field {
        val key = "$ownerDesc->$name"
        fieldCache[key]?.let { return it }
        val start = resolveClass(ownerDesc)
        var cur: Class<*>? = start
        while (cur != null) {
            try {
                val f = cur.getDeclaredField(name)
                f.isAccessible = true
                fieldCache[key] = f
                return f
            } catch (_: NoSuchFieldException) {
                cur = cur.superclass
            }
        }
        // Check interfaces for static constants
        for (iface in start.interfaces) {
            try {
                val f = iface.getField(name)
                f.isAccessible = true
                fieldCache[key] = f
                return f
            } catch (_: NoSuchFieldException) {
            }
        }
        throw NoSuchFieldException("Field not found: $ownerDesc->$name")
    }

    fun resolveMethod(ownerDesc: String, name: String, paramDescs: Array<String>): Method {
        val key = "$ownerDesc->$name(${paramDescs.joinToString("")})"
        methodCache[key]?.let { return it }
        val paramClasses = Array(paramDescs.size) { resolveClass(paramDescs[it]) }
        val start = resolveClass(ownerDesc)
        val found = findMethodInHierarchy(start, name, paramClasses)
            ?: throw NoSuchMethodException("Method not found: $key")
        found.isAccessible = true
        methodCache[key] = found
        return found
    }

    private fun findMethodInHierarchy(start: Class<*>, name: String, params: Array<Class<*>>): Method? {
        var cur: Class<*>? = start
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, *params)
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
        }
        val queue = ArrayDeque<Class<*>>()
        val visited = HashSet<Class<*>>()
        var c: Class<*>? = start
        while (c != null) {
            c.interfaces.forEach { if (visited.add(it)) queue.addLast(it) }
            c = c.superclass
        }
        while (queue.isNotEmpty()) {
            val iface = queue.removeFirst()
            try {
                return iface.getDeclaredMethod(name, *params)
            } catch (_: NoSuchMethodException) {
                iface.interfaces.forEach { if (visited.add(it)) queue.addLast(it) }
            }
        }
        return null
    }

    private fun resolveConstructor(ownerDesc: String, paramDescs: Array<String>): Constructor<*> {
        val key = "$ownerDesc-><init>(${paramDescs.joinToString("")})"
        ctorCache[key]?.let { return it }
        val paramClasses = Array(paramDescs.size) { resolveClass(paramDescs[it]) }
        val owner = resolveClass(ownerDesc)
        val ctor = owner.getDeclaredConstructor(*paramClasses)
        ctor.isAccessible = true
        ctorCache[key] = ctor
        return ctor
    }

    fun executePrefix(unit: CompiledUnit, thisObj: Any?, args: Array<Any?>): PrefixOutcome {
        val (regs, longs, paramStart) = allocateFrame(unit, thisObj, args)
        val out = runLoop(unit, regs, longs, startPc = 0, stopAtPc = unit.fallthroughPc)
        return if (out.fellThrough) {
            val updated = extractArgs(unit, regs, longs, paramStart)
            PrefixOutcome.Fallthrough(updated)
        } else {
            PrefixOutcome.EarlyReturn(coerceReturn(out.returnValue, unit.returnType))
        }
    }

    fun executeSuffix(unit: CompiledUnit, thisObj: Any?, args: Array<Any?>, origResult: Any?): Any? {
        val (regs, longs, _) = allocateFrame(unit, thisObj, args)
        val resReg = unit.suffixResultReg
        if (resReg >= 0) {
            writeTypedValue(regs, longs, resReg, origResult, unit.returnType)
        }
        val out = runLoop(unit, regs, longs, startPc = 0, stopAtPc = -1)
        return coerceReturn(out.returnValue, unit.returnType)
    }

    fun executeFull(unit: CompiledUnit, thisObj: Any?, args: Array<Any?>): Any? {
        val (regs, longs, _) = allocateFrame(unit, thisObj, args)
        val out = runLoop(unit, regs, longs, startPc = 0, stopAtPc = -1)
        return coerceReturn(out.returnValue, unit.returnType)
    }

    private data class Frame(val regs: Array<Any?>, val longs: LongArray, val paramStart: Int)

    private fun allocateFrame(unit: CompiledUnit, thisObj: Any?, args: Array<Any?>): Frame {
        val selfSlots = if (unit.isStatic) 0 else 1
        var pSlots = selfSlots
        for (pt in unit.paramTypes) {
            pSlots += if (pt == "J" || pt == "D") 2 else 1
        }
        val total = maxOf(unit.registerCount, pSlots)
        val regs = arrayOfNulls<Any?>(total)
        val longs = LongArray(total)
        val paramStart = total - pSlots
        var cursor = paramStart
        if (!unit.isStatic) {
            regs[cursor++] = thisObj
        }
        for (i in unit.paramTypes.indices) {
            val pt = unit.paramTypes[i]
            val arg = if (i < args.size) args[i] else null
            writeTypedValue(regs, longs, cursor, arg, pt)
            cursor += if (pt == "J" || pt == "D") 2 else 1
        }
        return Frame(regs, longs, paramStart)
    }

    private fun extractArgs(unit: CompiledUnit, regs: Array<Any?>, longs: LongArray, paramStart: Int): Array<Any?> {
        var cursor = paramStart + if (unit.isStatic) 0 else 1
        return Array(unit.paramTypes.size) { i ->
            val pt = unit.paramTypes[i]
            val v = readTypedValue(regs, longs, cursor, pt)
            cursor += if (pt == "J" || pt == "D") 2 else 1
            v
        }
    }

    private fun setPrim(regs: Array<Any?>, longs: LongArray, reg: Int, value: Long) {
        regs[reg] = null
        longs[reg] = value
    }

    private fun setObj(regs: Array<Any?>, longs: LongArray, reg: Int, value: Any?) {
        longs[reg] = 0L
        regs[reg] = value
    }

    private fun writeTypedValue(regs: Array<Any?>, longs: LongArray, reg: Int, value: Any?, desc: String) {
        when (desc) {
            "Z" -> setPrim(regs, longs, reg, if ((value as? Boolean) == true || ((value as? Number)?.toInt() ?: 0) != 0) 1L else 0L)
            "B" -> setPrim(regs, longs, reg, ((value as? Number)?.toByte()?.toInt() ?: 0).toLong())
            "S" -> setPrim(regs, longs, reg, ((value as? Number)?.toShort()?.toInt() ?: 0).toLong())
            "C" -> setPrim(regs, longs, reg, ((value as? Char)?.code ?: (value as? Number)?.toInt() ?: 0).toLong())
            "I" -> setPrim(regs, longs, reg, ((value as? Number)?.toInt() ?: 0).toLong())
            "F" -> setPrim(regs, longs, reg, java.lang.Float.floatToRawIntBits((value as? Number)?.toFloat() ?: 0f).toLong())
            "J" -> setPrim(regs, longs, reg, (value as? Number)?.toLong() ?: 0L)
            "D" -> setPrim(regs, longs, reg, java.lang.Double.doubleToRawLongBits((value as? Number)?.toDouble() ?: 0.0))
            else -> setObj(regs, longs, reg, value)
        }
    }

    private fun readTypedValue(regs: Array<Any?>, longs: LongArray, reg: Int, desc: String): Any? = when (desc) {
        "Z" -> longs[reg].toInt() != 0
        "B" -> longs[reg].toInt().toByte()
        "S" -> longs[reg].toInt().toShort()
        "C" -> longs[reg].toInt().toChar()
        "I" -> longs[reg].toInt()
        "F" -> java.lang.Float.intBitsToFloat(longs[reg].toInt())
        "J" -> longs[reg]
        "D" -> java.lang.Double.longBitsToDouble(longs[reg])
        else -> regs[reg]
    }

    private fun coerceReturn(value: Any?, returnDesc: String): Any? = when (returnDesc) {
        "V" -> null
        "Z" -> when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            else -> false
        }
        "B" -> (value as? Number)?.toByte() ?: 0.toByte()
        "S" -> (value as? Number)?.toShort() ?: 0.toShort()
        "C" -> when (value) {
            is Char -> value
            is Number -> value.toInt().toChar()
            else -> '\u0000'
        }
        "I" -> (value as? Number)?.toInt() ?: 0
        "J" -> (value as? Number)?.toLong() ?: 0L
        "F" -> (value as? Number)?.toFloat() ?: 0f
        "D" -> (value as? Number)?.toDouble() ?: 0.0
        else -> value
    }

    private data class LoopResult(val fellThrough: Boolean, val returnValue: Any?)

    private fun runLoop(
        unit: CompiledUnit,
        regs: Array<Any?>,
        longs: LongArray,
        startPc: Int,
        stopAtPc: Int,
    ): LoopResult {
        val insns = unit.instructions
        var pc = startPc
        var lastResultObj: Any? = null
        var lastResultLong = 0L
        var lastException: Throwable? = null
        var steps = 0

        while (true) {
            if (stopAtPc >= 0 && pc == stopAtPc) {
                return LoopResult(fellThrough = true, returnValue = null)
            }
            if (pc !in insns.indices) {
                return LoopResult(fellThrough = true, returnValue = null)
            }
            if (++steps > 500_000) {
                throw IllegalStateException("DalvikVm step limit exceeded in ${unit.signature}")
            }

            val ins = insns[pc]
            try {
                when (ins.opName) {
                    "NOP" -> pc++

                    "MOVE", "MOVE_FROM16", "MOVE_16" -> {
                        longs[ins.regA] = longs[ins.regB]
                        regs[ins.regA] = regs[ins.regB]
                        pc++
                    }
                    "MOVE_WIDE", "MOVE_WIDE_FROM16", "MOVE_WIDE_16" -> {
                        setPrim(regs, longs, ins.regA, longs[ins.regB])
                        pc++
                    }
                    "MOVE_OBJECT", "MOVE_OBJECT_FROM16", "MOVE_OBJECT_16" -> {
                        setObj(regs, longs, ins.regA, regs[ins.regB])
                        pc++
                    }

                    "MOVE_RESULT" -> {
                        setPrim(regs, longs, ins.regA, lastResultLong)
                        pc++
                    }
                    "MOVE_RESULT_WIDE" -> {
                        setPrim(regs, longs, ins.regA, lastResultLong)
                        pc++
                    }
                    "MOVE_RESULT_OBJECT" -> {
                        setObj(regs, longs, ins.regA, lastResultObj)
                        pc++
                    }
                    "MOVE_EXCEPTION" -> {
                        setObj(regs, longs, ins.regA, lastException)
                        lastException = null
                        pc++
                    }

                    "RETURN_VOID" -> return LoopResult(false, null)
                    "RETURN" -> return LoopResult(false, readTypedValue(regs, longs, ins.regA, unit.returnType))
                    "RETURN_WIDE" -> return LoopResult(false, readTypedValue(regs, longs, ins.regA, unit.returnType))
                    "RETURN_OBJECT" -> return LoopResult(false, regs[ins.regA])

                    "CONST_4", "CONST_16", "CONST", "CONST_HIGH16" -> {
                        setPrim(regs, longs, ins.regA, ins.literal)
                        pc++
                    }
                    "CONST_WIDE_16", "CONST_WIDE_32", "CONST_WIDE", "CONST_WIDE_HIGH16" -> {
                        setPrim(regs, longs, ins.regA, ins.literal)
                        pc++
                    }
                    "CONST_STRING", "CONST_STRING_JUMBO" -> {
                        setObj(regs, longs, ins.regA, ins.refStr1)
                        pc++
                    }
                    "CONST_CLASS" -> {
                        setObj(regs, longs, ins.regA, resolveClass(ins.refStr1))
                        pc++
                    }

                    "MONITOR_ENTER", "MONITOR_EXIT" -> pc++

                    "CHECK_CAST" -> {
                        val obj = regs[ins.regA]
                        if (obj != null && obj !is UninitializedInstance) {
                            val targetCls = resolveClass(ins.refStr1)
                            if (!targetCls.isInstance(obj)) {
                                throw ClassCastException("${obj::class.java.name} cannot be cast to ${targetCls.name}")
                            }
                        }
                        pc++
                    }
                    "INSTANCE_OF" -> {
                        val obj = regs[ins.regB]
                        val targetCls = resolveClass(ins.refStr1)
                        setPrim(regs, longs, ins.regA, if (obj != null && targetCls.isInstance(obj)) 1L else 0L)
                        pc++
                    }
                    "ARRAY_LENGTH" -> {
                        val arr = regs[ins.regB] ?: throw NullPointerException("array-length on null")
                        setPrim(regs, longs, ins.regA, JArray.getLength(arr).toLong())
                        pc++
                    }
                    "NEW_INSTANCE" -> {
                        val cls = resolveClass(ins.refStr1)
                        setObj(regs, longs, ins.regA, UninitializedInstance(cls))
                        pc++
                    }
                    "NEW_ARRAY" -> {
                        val len = longs[ins.regB].toInt()
                        val elemCls = resolveClass(ins.refStr1.substring(1))
                        setObj(regs, longs, ins.regA, JArray.newInstance(elemCls, len))
                        pc++
                    }
                    "FILLED_NEW_ARRAY", "FILLED_NEW_ARRAY_RANGE" -> {
                        val rList = ins.regs ?: IntArray(0)
                        val elemDesc = ins.refStr1.substring(1)
                        val elemCls = resolveClass(elemDesc)
                        val arr = JArray.newInstance(elemCls, rList.size)
                        for (i in rList.indices) {
                            JArray.set(arr, i, readTypedValue(regs, longs, rList[i], elemDesc))
                        }
                        lastResultObj = arr
                        pc++
                    }
                    "FILL_ARRAY_DATA" -> {
                        val arr = regs[ins.regA] ?: throw NullPointerException("fill-array-data on null")
                        val bytes = ins.arrayData
                        val w = ins.arrayElemWidth
                        if (bytes != null && w > 0) {
                            val count = bytes.size / w
                            when (arr) {
                                is ByteArray -> for (i in 0 until count) arr[i] = bytes[i]
                                is BooleanArray -> for (i in 0 until count) arr[i] = bytes[i].toInt() != 0
                                is ShortArray -> for (i in 0 until count) arr[i] = readLe(bytes, i * 2, 2).toShort()
                                is CharArray -> for (i in 0 until count) arr[i] = readLe(bytes, i * 2, 2).toInt().toChar()
                                is IntArray -> for (i in 0 until count) arr[i] = readLe(bytes, i * 4, 4).toInt()
                                is FloatArray -> for (i in 0 until count) arr[i] = java.lang.Float.intBitsToFloat(readLe(bytes, i * 4, 4).toInt())
                                is LongArray -> for (i in 0 until count) arr[i] = readLe(bytes, i * 8, 8)
                                is DoubleArray -> for (i in 0 until count) arr[i] = java.lang.Double.longBitsToDouble(readLe(bytes, i * 8, 8))
                            }
                        }
                        pc++
                    }

                    "THROW" -> {
                        val ex = regs[ins.regA] as? Throwable ?: NullPointerException("throw null")
                        throw ex
                    }
                    "GOTO", "GOTO_16", "GOTO_32" -> pc = ins.targetPc

                    "PACKED_SWITCH", "SPARSE_SWITCH" -> {
                        val key = longs[ins.regA].toInt()
                        val keys = ins.switchKeys
                        val targets = ins.switchTargets
                        var matched = -1
                        if (keys != null && targets != null) {
                            val idx = keys.indexOfFirst { it == key }
                            if (idx >= 0) matched = targets[idx]
                        }
                        pc = if (matched >= 0) matched else pc + 1
                    }

                    "CMPL_FLOAT" -> {
                        val a = java.lang.Float.intBitsToFloat(longs[ins.regB].toInt())
                        val b = java.lang.Float.intBitsToFloat(longs[ins.regC].toInt())
                        setPrim(regs, longs, ins.regA, when {
                            a.isNaN() || b.isNaN() -> -1L
                            a > b -> 1L
                            a < b -> -1L
                            else -> 0L
                        })
                        pc++
                    }
                    "CMPG_FLOAT" -> {
                        val a = java.lang.Float.intBitsToFloat(longs[ins.regB].toInt())
                        val b = java.lang.Float.intBitsToFloat(longs[ins.regC].toInt())
                        setPrim(regs, longs, ins.regA, when {
                            a.isNaN() || b.isNaN() -> 1L
                            a > b -> 1L
                            a < b -> -1L
                            else -> 0L
                        })
                        pc++
                    }
                    "CMPL_DOUBLE" -> {
                        val a = java.lang.Double.longBitsToDouble(longs[ins.regB])
                        val b = java.lang.Double.longBitsToDouble(longs[ins.regC])
                        setPrim(regs, longs, ins.regA, when {
                            a.isNaN() || b.isNaN() -> -1L
                            a > b -> 1L
                            a < b -> -1L
                            else -> 0L
                        })
                        pc++
                    }
                    "CMPG_DOUBLE" -> {
                        val a = java.lang.Double.longBitsToDouble(longs[ins.regB])
                        val b = java.lang.Double.longBitsToDouble(longs[ins.regC])
                        setPrim(regs, longs, ins.regA, when {
                            a.isNaN() || b.isNaN() -> 1L
                            a > b -> 1L
                            a < b -> -1L
                            else -> 0L
                        })
                        pc++
                    }
                    "CMP_LONG" -> {
                        val a = longs[ins.regB]
                        val b = longs[ins.regC]
                        setPrim(regs, longs, ins.regA, a.compareTo(b).toLong())
                        pc++
                    }

                    "IF_EQ" -> {
                        val eq = if (regs[ins.regA] != null || regs[ins.regB] != null) {
                            regs[ins.regA] === regs[ins.regB]
                        } else {
                            longs[ins.regA].toInt() == longs[ins.regB].toInt()
                        }
                        pc = if (eq) ins.targetPc else pc + 1
                    }
                    "IF_NE" -> {
                        val ne = if (regs[ins.regA] != null || regs[ins.regB] != null) {
                            regs[ins.regA] !== regs[ins.regB]
                        } else {
                            longs[ins.regA].toInt() != longs[ins.regB].toInt()
                        }
                        pc = if (ne) ins.targetPc else pc + 1
                    }
                    "IF_LT" -> pc = if (longs[ins.regA].toInt() < longs[ins.regB].toInt()) ins.targetPc else pc + 1
                    "IF_GE" -> pc = if (longs[ins.regA].toInt() >= longs[ins.regB].toInt()) ins.targetPc else pc + 1
                    "IF_GT" -> pc = if (longs[ins.regA].toInt() > longs[ins.regB].toInt()) ins.targetPc else pc + 1
                    "IF_LE" -> pc = if (longs[ins.regA].toInt() <= longs[ins.regB].toInt()) ins.targetPc else pc + 1

                    "IF_EQZ" -> {
                        val isZero = regs[ins.regA] == null && longs[ins.regA].toInt() == 0
                        pc = if (isZero) ins.targetPc else pc + 1
                    }
                    "IF_NEZ" -> {
                        val isNonZero = regs[ins.regA] != null || longs[ins.regA].toInt() != 0
                        pc = if (isNonZero) ins.targetPc else pc + 1
                    }
                    "IF_LTZ" -> pc = if (longs[ins.regA].toInt() < 0) ins.targetPc else pc + 1
                    "IF_GEZ" -> pc = if (longs[ins.regA].toInt() >= 0) ins.targetPc else pc + 1
                    "IF_GTZ" -> pc = if (longs[ins.regA].toInt() > 0) ins.targetPc else pc + 1
                    "IF_LEZ" -> pc = if (longs[ins.regA].toInt() <= 0) ins.targetPc else pc + 1

                    // Array gets & puts
                    "AGET" -> {
                        val arr = regs[ins.regB]!!; val idx = longs[ins.regC].toInt()
                        setPrim(regs, longs, ins.regA, if (arr is FloatArray) java.lang.Float.floatToRawIntBits(arr[idx]).toLong() else (arr as IntArray)[idx].toLong())
                        pc++
                    }
                    "AGET_WIDE" -> {
                        val arr = regs[ins.regB]!!; val idx = longs[ins.regC].toInt()
                        setPrim(regs, longs, ins.regA, if (arr is DoubleArray) java.lang.Double.doubleToRawLongBits(arr[idx]) else (arr as LongArray)[idx])
                        pc++
                    }
                    "AGET_OBJECT" -> {
                        setObj(regs, longs, ins.regA, JArray.get(regs[ins.regB]!!, longs[ins.regC].toInt()))
                        pc++
                    }
                    "AGET_BOOLEAN" -> {
                        setPrim(regs, longs, ins.regA, if ((regs[ins.regB] as BooleanArray)[longs[ins.regC].toInt()]) 1L else 0L)
                        pc++
                    }
                    "AGET_BYTE" -> {
                        setPrim(regs, longs, ins.regA, (regs[ins.regB] as ByteArray)[longs[ins.regC].toInt()].toLong())
                        pc++
                    }
                    "AGET_CHAR" -> {
                        setPrim(regs, longs, ins.regA, (regs[ins.regB] as CharArray)[longs[ins.regC].toInt()].code.toLong())
                        pc++
                    }
                    "AGET_SHORT" -> {
                        setPrim(regs, longs, ins.regA, (regs[ins.regB] as ShortArray)[longs[ins.regC].toInt()].toLong())
                        pc++
                    }
                    "APUT" -> {
                        val arr = regs[ins.regB]!!; val idx = longs[ins.regC].toInt()
                        if (arr is FloatArray) arr[idx] = java.lang.Float.intBitsToFloat(longs[ins.regA].toInt())
                        else (arr as IntArray)[idx] = longs[ins.regA].toInt()
                        pc++
                    }
                    "APUT_WIDE" -> {
                        val arr = regs[ins.regB]!!; val idx = longs[ins.regC].toInt()
                        if (arr is DoubleArray) arr[idx] = java.lang.Double.longBitsToDouble(longs[ins.regA])
                        else (arr as LongArray)[idx] = longs[ins.regA]
                        pc++
                    }
                    "APUT_OBJECT" -> {
                        JArray.set(regs[ins.regB]!!, longs[ins.regC].toInt(), regs[ins.regA])
                        pc++
                    }
                    "APUT_BOOLEAN" -> {
                        (regs[ins.regB] as BooleanArray)[longs[ins.regC].toInt()] = longs[ins.regA].toInt() != 0
                        pc++
                    }
                    "APUT_BYTE" -> {
                        (regs[ins.regB] as ByteArray)[longs[ins.regC].toInt()] = longs[ins.regA].toByte()
                        pc++
                    }
                    "APUT_CHAR" -> {
                        (regs[ins.regB] as CharArray)[longs[ins.regC].toInt()] = longs[ins.regA].toInt().toChar()
                        pc++
                    }
                    "APUT_SHORT" -> {
                        (regs[ins.regB] as ShortArray)[longs[ins.regC].toInt()] = longs[ins.regA].toShort()
                        pc++
                    }

                    // Field gets & puts
                    "IGET", "IGET_WIDE", "IGET_OBJECT", "IGET_BOOLEAN", "IGET_BYTE", "IGET_CHAR", "IGET_SHORT" -> {
                        val f = resolveField(ins.refStr1, ins.refStr2)
                        val obj = regs[ins.regB] ?: throw NullPointerException("iget ${ins.refStr1}->${ins.refStr2} on null")
                        val v = f.get(obj)
                        writeTypedValue(regs, longs, ins.regA, v, ins.refStr3)
                        pc++
                    }
                    "IPUT", "IPUT_WIDE", "IPUT_OBJECT", "IPUT_BOOLEAN", "IPUT_BYTE", "IPUT_CHAR", "IPUT_SHORT" -> {
                        val f = resolveField(ins.refStr1, ins.refStr2)
                        val obj = regs[ins.regB] ?: throw NullPointerException("iput ${ins.refStr1}->${ins.refStr2} on null")
                        val v = readTypedValue(regs, longs, ins.regA, ins.refStr3)
                        f.set(obj, v)
                        pc++
                    }
                    "SGET", "SGET_WIDE", "SGET_OBJECT", "SGET_BOOLEAN", "SGET_BYTE", "SGET_CHAR", "SGET_SHORT" -> {
                        val f = resolveField(ins.refStr1, ins.refStr2)
                        val v = f.get(null)
                        writeTypedValue(regs, longs, ins.regA, v, ins.refStr3)
                        pc++
                    }
                    "SPUT", "SPUT_WIDE", "SPUT_OBJECT", "SPUT_BOOLEAN", "SPUT_BYTE", "SPUT_CHAR", "SPUT_SHORT" -> {
                        val f = resolveField(ins.refStr1, ins.refStr2)
                        val v = readTypedValue(regs, longs, ins.regA, ins.refStr3)
                        f.set(null, v)
                        pc++
                    }

                    // Invokes
                    "INVOKE_VIRTUAL", "INVOKE_VIRTUAL_RANGE",
                    "INVOKE_SUPER", "INVOKE_SUPER_RANGE",
                    "INVOKE_DIRECT", "INVOKE_DIRECT_RANGE",
                    "INVOKE_STATIC", "INVOKE_STATIC_RANGE",
                    "INVOKE_INTERFACE", "INVOKE_INTERFACE_RANGE" -> {
                        val isStaticCall = ins.opName.startsWith("INVOKE_STATIC")
                        val isSuperCall = ins.opName.startsWith("INVOKE_SUPER")
                        val isDirectCall = ins.opName.startsWith("INVOKE_DIRECT")
                        val rList = ins.regs ?: IntArray(0)
                        var rCursor = 0
                        val receiver = if (isStaticCall) null else regs[rList[rCursor++]]
                        val callArgs = Array<Any?>(ins.refParams.size) { pIdx ->
                            val pt = ins.refParams[pIdx]
                            val v = readTypedValue(regs, longs, rList[rCursor], pt)
                            rCursor += if (pt == "J" || pt == "D") 2 else 1
                            v
                        }

                        if (isDirectCall && ins.refStr2 == "<init>") {
                            val uninit = receiver as? UninitializedInstance
                            val ctor = resolveConstructor(ins.refStr1, ins.refParams)
                            val created = try {
                                if (uninit != null && uninit.clazz != ctor.declaringClass) {
                                    // R8 inlined subclass.<init> into caller, calling super.<init>() directly on NEW_INSTANCE(subclass).
                                    val instance = allocateUninitialized(uninit.clazz)
                                    if (ctor.declaringClass != Any::class.java) {
                                        @Suppress("UNCHECKED_CAST")
                                        val invoker = xposed.getInvoker(ctor as Constructor<Any>)
                                        invoker.setType(XposedInterface.Invoker.Type.ORIGIN)
                                        val special = invoker.javaClass.methods.firstOrNull {
                                            it.name == "invokeSpecial" && it.parameterCount == 2
                                        }
                                        special?.invoke(invoker, instance, callArgs)
                                    }
                                    instance
                                } else {
                                    ctor.newInstance(*callArgs)
                                }
                            } catch (e: InvocationTargetException) {
                                throw e.targetException ?: e
                            }
                            if (uninit != null) {
                                for (k in regs.indices) {
                                    if (regs[k] === uninit) regs[k] = created
                                }
                            } else if (rList.isNotEmpty()) {
                                regs[rList[0]] = created
                            }
                        } else {
                            val m = resolveMethod(ins.refStr1, ins.refStr2, ins.refParams)
                            val res = try {
                                when {
                                    isStaticCall -> m.invoke(null, *callArgs)
                                    isSuperCall || isDirectCall -> {
                                        val recv = receiver ?: throw NullPointerException("invoke ${ins.refStr1}->${ins.refStr2} on null")
                                        xposed.getInvoker(m).invokeSpecial(recv, *callArgs)
                                    }
                                    else -> {
                                        val recv = receiver ?: throw NullPointerException("invoke ${ins.refStr1}->${ins.refStr2} on null")
                                        m.invoke(recv, *callArgs)
                                    }
                                }
                            } catch (e: InvocationTargetException) {
                                throw e.targetException ?: e
                            }
                            when (ins.refStr3) {
                                "V" -> {}
                                "Z" -> lastResultLong = if ((res as? Boolean) == true) 1L else 0L
                                "B" -> lastResultLong = (res as Number).toByte().toLong()
                                "S" -> lastResultLong = (res as Number).toShort().toLong()
                                "C" -> lastResultLong = (res as Char).code.toLong()
                                "I" -> lastResultLong = (res as Number).toInt().toLong()
                                "J" -> lastResultLong = (res as Number).toLong()
                                "F" -> lastResultLong = java.lang.Float.floatToRawIntBits((res as Number).toFloat()).toLong()
                                "D" -> lastResultLong = java.lang.Double.doubleToRawLongBits((res as Number).toDouble())
                                else -> lastResultObj = res
                            }
                        }
                        pc++
                    }

                    // Unary ops & conversions
                    "NEG_INT" -> { setPrim(regs, longs, ins.regA, (-longs[ins.regB].toInt()).toLong()); pc++ }
                    "NOT_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt().inv()).toLong()); pc++ }
                    "NEG_LONG" -> { setPrim(regs, longs, ins.regA, -longs[ins.regB]); pc++ }
                    "NOT_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB].inv()); pc++ }
                    "NEG_FLOAT" -> { setPrim(regs, longs, ins.regA, java.lang.Float.floatToRawIntBits(-java.lang.Float.intBitsToFloat(longs[ins.regB].toInt())).toLong()); pc++ }
                    "NEG_DOUBLE" -> { setPrim(regs, longs, ins.regA, java.lang.Double.doubleToRawLongBits(-java.lang.Double.longBitsToDouble(longs[ins.regB]))); pc++ }
                    "INT_TO_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB].toInt().toLong()); pc++ }
                    "INT_TO_FLOAT" -> { setPrim(regs, longs, ins.regA, java.lang.Float.floatToRawIntBits(longs[ins.regB].toInt().toFloat()).toLong()); pc++ }
                    "INT_TO_DOUBLE" -> { setPrim(regs, longs, ins.regA, java.lang.Double.doubleToRawLongBits(longs[ins.regB].toInt().toDouble())); pc++ }
                    "LONG_TO_INT" -> { setPrim(regs, longs, ins.regA, longs[ins.regB].toInt().toLong()); pc++ }
                    "LONG_TO_FLOAT" -> { setPrim(regs, longs, ins.regA, java.lang.Float.floatToRawIntBits(longs[ins.regB].toFloat()).toLong()); pc++ }
                    "LONG_TO_DOUBLE" -> { setPrim(regs, longs, ins.regA, java.lang.Double.doubleToRawLongBits(longs[ins.regB].toDouble())); pc++ }
                    "FLOAT_TO_INT" -> { setPrim(regs, longs, ins.regA, java.lang.Float.intBitsToFloat(longs[ins.regB].toInt()).toInt().toLong()); pc++ }
                    "FLOAT_TO_LONG" -> { setPrim(regs, longs, ins.regA, java.lang.Float.intBitsToFloat(longs[ins.regB].toInt()).toLong()); pc++ }
                    "FLOAT_TO_DOUBLE" -> { setPrim(regs, longs, ins.regA, java.lang.Double.doubleToRawLongBits(java.lang.Float.intBitsToFloat(longs[ins.regB].toInt()).toDouble())); pc++ }
                    "DOUBLE_TO_INT" -> { setPrim(regs, longs, ins.regA, java.lang.Double.longBitsToDouble(longs[ins.regB]).toInt().toLong()); pc++ }
                    "DOUBLE_TO_LONG" -> { setPrim(regs, longs, ins.regA, java.lang.Double.longBitsToDouble(longs[ins.regB]).toLong()); pc++ }
                    "DOUBLE_TO_FLOAT" -> { setPrim(regs, longs, ins.regA, java.lang.Float.floatToRawIntBits(java.lang.Double.longBitsToDouble(longs[ins.regB]).toFloat()).toLong()); pc++ }
                    "INT_TO_BYTE" -> { setPrim(regs, longs, ins.regA, longs[ins.regB].toInt().toByte().toInt().toLong()); pc++ }
                    "INT_TO_CHAR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() and 0xffff).toLong()); pc++ }
                    "INT_TO_SHORT" -> { setPrim(regs, longs, ins.regA, longs[ins.regB].toInt().toShort().toInt().toLong()); pc++ }

                    // Int binary ops (3-reg, 2addr, lit16, lit8)
                    "ADD_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() + longs[ins.regC].toInt()).toLong()); pc++ }
                    "SUB_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() - longs[ins.regC].toInt()).toLong()); pc++ }
                    "MUL_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() * longs[ins.regC].toInt()).toLong()); pc++ }
                    "DIV_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() / longs[ins.regC].toInt()).toLong()); pc++ }
                    "REM_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() % longs[ins.regC].toInt()).toLong()); pc++ }
                    "AND_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() and longs[ins.regC].toInt()).toLong()); pc++ }
                    "OR_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() or longs[ins.regC].toInt()).toLong()); pc++ }
                    "XOR_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() xor longs[ins.regC].toInt()).toLong()); pc++ }
                    "SHL_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() shl longs[ins.regC].toInt()).toLong()); pc++ }
                    "SHR_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() shr longs[ins.regC].toInt()).toLong()); pc++ }
                    "USHR_INT" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() ushr longs[ins.regC].toInt()).toLong()); pc++ }

                    "ADD_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() + longs[ins.regB].toInt()).toLong()); pc++ }
                    "SUB_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() - longs[ins.regB].toInt()).toLong()); pc++ }
                    "MUL_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() * longs[ins.regB].toInt()).toLong()); pc++ }
                    "DIV_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() / longs[ins.regB].toInt()).toLong()); pc++ }
                    "REM_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() % longs[ins.regB].toInt()).toLong()); pc++ }
                    "AND_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() and longs[ins.regB].toInt()).toLong()); pc++ }
                    "OR_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() or longs[ins.regB].toInt()).toLong()); pc++ }
                    "XOR_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() xor longs[ins.regB].toInt()).toLong()); pc++ }
                    "SHL_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() shl longs[ins.regB].toInt()).toLong()); pc++ }
                    "SHR_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() shr longs[ins.regB].toInt()).toLong()); pc++ }
                    "USHR_INT_2ADDR" -> { setPrim(regs, longs, ins.regA, (longs[ins.regA].toInt() ushr longs[ins.regB].toInt()).toLong()); pc++ }

                    "ADD_INT_LIT16", "ADD_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() + ins.literal.toInt()).toLong()); pc++ }
                    "RSUB_INT", "RSUB_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (ins.literal.toInt() - longs[ins.regB].toInt()).toLong()); pc++ }
                    "MUL_INT_LIT16", "MUL_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() * ins.literal.toInt()).toLong()); pc++ }
                    "DIV_INT_LIT16", "DIV_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() / ins.literal.toInt()).toLong()); pc++ }
                    "REM_INT_LIT16", "REM_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() % ins.literal.toInt()).toLong()); pc++ }
                    "AND_INT_LIT16", "AND_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() and ins.literal.toInt()).toLong()); pc++ }
                    "OR_INT_LIT16", "OR_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() or ins.literal.toInt()).toLong()); pc++ }
                    "XOR_INT_LIT16", "XOR_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() xor ins.literal.toInt()).toLong()); pc++ }
                    "SHL_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() shl ins.literal.toInt()).toLong()); pc++ }
                    "SHR_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() shr ins.literal.toInt()).toLong()); pc++ }
                    "USHR_INT_LIT8" -> { setPrim(regs, longs, ins.regA, (longs[ins.regB].toInt() ushr ins.literal.toInt()).toLong()); pc++ }

                    // Long binary ops
                    "ADD_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] + longs[ins.regC]); pc++ }
                    "SUB_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] - longs[ins.regC]); pc++ }
                    "MUL_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] * longs[ins.regC]); pc++ }
                    "DIV_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] / longs[ins.regC]); pc++ }
                    "REM_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] % longs[ins.regC]); pc++ }
                    "AND_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] and longs[ins.regC]); pc++ }
                    "OR_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] or longs[ins.regC]); pc++ }
                    "XOR_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] xor longs[ins.regC]); pc++ }
                    "SHL_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] shl longs[ins.regC].toInt()); pc++ }
                    "SHR_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] shr longs[ins.regC].toInt()); pc++ }
                    "USHR_LONG" -> { setPrim(regs, longs, ins.regA, longs[ins.regB] ushr longs[ins.regC].toInt()); pc++ }

                    "ADD_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] + longs[ins.regB]); pc++ }
                    "SUB_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] - longs[ins.regB]); pc++ }
                    "MUL_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] * longs[ins.regB]); pc++ }
                    "DIV_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] / longs[ins.regB]); pc++ }
                    "REM_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] % longs[ins.regB]); pc++ }
                    "AND_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] and longs[ins.regB]); pc++ }
                    "OR_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] or longs[ins.regB]); pc++ }
                    "XOR_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] xor longs[ins.regB]); pc++ }
                    "SHL_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] shl longs[ins.regB].toInt()); pc++ }
                    "SHR_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] shr longs[ins.regB].toInt()); pc++ }
                    "USHR_LONG_2ADDR" -> { setPrim(regs, longs, ins.regA, longs[ins.regA] ushr longs[ins.regB].toInt()); pc++ }

                    // Float & Double binary ops
                    "ADD_FLOAT" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regB]) + fVal(longs[ins.regC]))); pc++ }
                    "SUB_FLOAT" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regB]) - fVal(longs[ins.regC]))); pc++ }
                    "MUL_FLOAT" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regB]) * fVal(longs[ins.regC]))); pc++ }
                    "DIV_FLOAT" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regB]) / fVal(longs[ins.regC]))); pc++ }
                    "REM_FLOAT" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regB]) % fVal(longs[ins.regC]))); pc++ }
                    "ADD_FLOAT_2ADDR" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regA]) + fVal(longs[ins.regB]))); pc++ }
                    "SUB_FLOAT_2ADDR" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regA]) - fVal(longs[ins.regB]))); pc++ }
                    "MUL_FLOAT_2ADDR" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regA]) * fVal(longs[ins.regB]))); pc++ }
                    "DIV_FLOAT_2ADDR" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regA]) / fVal(longs[ins.regB]))); pc++ }
                    "REM_FLOAT_2ADDR" -> { setPrim(regs, longs, ins.regA, fBits(fVal(longs[ins.regA]) % fVal(longs[ins.regB]))); pc++ }

                    "ADD_DOUBLE" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regB]) + dVal(longs[ins.regC]))); pc++ }
                    "SUB_DOUBLE" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regB]) - dVal(longs[ins.regC]))); pc++ }
                    "MUL_DOUBLE" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regB]) * dVal(longs[ins.regC]))); pc++ }
                    "DIV_DOUBLE" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regB]) / dVal(longs[ins.regC]))); pc++ }
                    "REM_DOUBLE" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regB]) % dVal(longs[ins.regC]))); pc++ }
                    "ADD_DOUBLE_2ADDR" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regA]) + dVal(longs[ins.regB]))); pc++ }
                    "SUB_DOUBLE_2ADDR" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regA]) - dVal(longs[ins.regB]))); pc++ }
                    "MUL_DOUBLE_2ADDR" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regA]) * dVal(longs[ins.regB]))); pc++ }
                    "DIV_DOUBLE_2ADDR" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regA]) / dVal(longs[ins.regB]))); pc++ }
                    "REM_DOUBLE_2ADDR" -> { setPrim(regs, longs, ins.regA, dBits(dVal(longs[ins.regA]) % dVal(longs[ins.regB]))); pc++ }

                    else -> throw UnsupportedOperationException("Unsupported Dalvik opcode ${ins.opName} at pc=$pc in ${unit.signature}")
                }
            } catch (ex: Throwable) {
                val handlerPc = findExceptionHandler(unit.tryBlocks, pc, ex)
                if (handlerPc >= 0) {
                    lastException = ex
                    pc = handlerPc
                } else {
                    throw ex
                }
            }
        }
    }

    private fun findExceptionHandler(tryBlocks: Array<VmTryBlock>, pc: Int, ex: Throwable): Int {
        for (tb in tryBlocks) {
            if (pc in tb.startPc until tb.endPc) {
                for (i in tb.handlerTypes.indices) {
                    val t = tb.handlerTypes[i]
                    if (t.isEmpty()) return tb.handlerPcs[i]
                    val exCls = runCatching { resolveClass(t) }.getOrNull()
                    if (exCls != null && exCls.isInstance(ex)) {
                        return tb.handlerPcs[i]
                    }
                }
            }
        }
        return -1
    }

    private fun fVal(bits: Long): Float = java.lang.Float.intBitsToFloat(bits.toInt())
    private fun fBits(v: Float): Long = java.lang.Float.floatToRawIntBits(v).toLong()
    private fun dVal(bits: Long): Double = java.lang.Double.longBitsToDouble(bits)
    private fun dBits(v: Double): Long = java.lang.Double.doubleToRawLongBits(v)

    private fun readLe(bytes: ByteArray, offset: Int, width: Int): Long {
        var v = 0L
        for (b in 0 until width) {
            v = v or ((bytes[offset + b].toLong() and 0xffL) shl (b * 8))
        }
        return v
    }
}
