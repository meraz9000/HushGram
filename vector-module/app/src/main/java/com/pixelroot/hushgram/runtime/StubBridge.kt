package com.pixelroot.hushgram.runtime

import android.util.Log

/**
 * Bridge invoked by HushGram's generated extension stub methods.
 * Delegates each stub call to the exact Morphe-compiled bytecode unit in [DalvikVm].
 */
object StubBridge {
    private const val TAG = "HushGramStubBridge"

    @Volatile
    private var vm: DalvikVm? = null

    @Volatile
    private var plan: HushGramPlan? = null

    fun initialize(plan: HushGramPlan, vm: DalvikVm) {
        this.plan = plan
        this.vm = vm
    }

    @JvmStatic
    fun invokeObject(stubId: Int, vararg args: Any?): Any? {
        val v = vm ?: return null
        val p = plan ?: return null
        if (stubId !in p.unitsById.indices) return null
        return try {
            @Suppress("UNCHECKED_CAST")
            v.executeFull(p.unitsById[stubId], null, args as Array<Any?>)
        } catch (t: Throwable) {
            Log.w(TAG, "Stub #$stubId (${p.unitsById[stubId].signature}) threw", t)
            null
        }
    }

    @JvmStatic
    fun invokeBoolean(stubId: Int, vararg args: Any?): Boolean {
        val res = invokeObject(stubId, *args)
        return when (res) {
            is Boolean -> res
            is Number -> res.toInt() != 0
            else -> false
        }
    }

    @JvmStatic
    fun invokeInt(stubId: Int, vararg args: Any?): Int {
        val res = invokeObject(stubId, *args)
        return when (res) {
            is Number -> res.toInt()
            is Boolean -> if (res) 1 else 0
            else -> 0
        }
    }

    @JvmStatic
    fun invokeLong(stubId: Int, vararg args: Any?): Long {
        val res = invokeObject(stubId, *args)
        return (res as? Number)?.toLong() ?: 0L
    }

    @JvmStatic
    fun invokeFloat(stubId: Int, vararg args: Any?): Float {
        val res = invokeObject(stubId, *args)
        return (res as? Number)?.toFloat() ?: 0f
    }

    @JvmStatic
    fun invokeDouble(stubId: Int, vararg args: Any?): Double {
        val res = invokeObject(stubId, *args)
        return (res as? Number)?.toDouble() ?: 0.0
    }

    @JvmStatic
    fun invokeVoid(stubId: Int, vararg args: Any?) {
        val v = vm ?: return
        val p = plan ?: return
        if (stubId !in p.unitsById.indices) return
        try {
            @Suppress("UNCHECKED_CAST")
            v.executeFull(p.unitsById[stubId], null, args as Array<Any?>)
        } catch (t: Throwable) {
            Log.w(TAG, "Stub #$stubId (${p.unitsById[stubId].signature}) threw", t)
        }
    }
}
