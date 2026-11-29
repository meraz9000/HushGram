package com.pixelroot.hushgram.extractor

import app.morphe.patcher.patch.BytecodePatchContext
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

fun runProbe458(ctx: BytecodePatchContext) {
    println("=== 1. LX/0Iyv; calls to getModuleName and LX/08Ep; ===")
    ctx.classDefByOrNull("LX/0Iyv;")?.methods?.forEach { m ->
        val code = m.implementation?.instructions?.toList().orEmpty()
        val hasEp = code.any { ((it as? ReferenceInstruction)?.reference as? MethodReference)?.definingClass == "LX/08Ep;" }
        if (hasEp) {
            println("  LX/0Iyv;->${m.name}(${m.parameterTypes.joinToString("")})")
            code.forEachIndexed { idx, ins ->
                val mr = (ins as? ReferenceInstruction)?.reference as? MethodReference
                if (mr != null && (mr.definingClass == "LX/08Ep;" || mr.name == "getModuleName")) {
                    val regs = when (ins) {
                        is RegisterRangeInstruction -> (ins.startRegister until ins.startRegister + ins.registerCount).toList()
                        is FiveRegisterInstruction -> listOf(ins.registerC, ins.registerD, ins.registerE, ins.registerF, ins.registerG).take(ins.registerCount)
                        else -> emptyList()
                    }
                    println("    [$idx] ${ins.opcode} regs=$regs $mr")
                }
            }
        }
    }

    println("\n=== 2. LX/08Ex; <init> String field stores ===")
    ctx.classDefByOrNull("LX/08Ex;")?.methods?.filter { it.name == "<init>" }?.forEach { m ->
        val pStart = m.implementation!!.registerCount - (1 + m.parameterTypes.size)
        println("  LX/08Ex;-><init> regCount=${m.implementation!!.registerCount} p0=v$pStart params=${m.parameterTypes.mapIndexed { i, t -> "p${i+1}(v${pStart+1+i}):$t" }}")
        m.implementation?.instructions?.forEachIndexed { idx, ins ->
            if (ins.opcode == Opcode.IPUT_OBJECT) {
                val fr = (ins as ReferenceInstruction).reference as FieldReference
                if (fr.type == "Ljava/lang/String;") {
                    println("    [$idx] IPUT_OBJECT v${(ins as TwoRegisterInstruction).registerA} -> ${fr.name}:String")
                }
            }
        }
    }
}
