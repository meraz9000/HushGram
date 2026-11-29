package app.morphe.patcher.extensions

import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.patcher.util.smali.SmaliCompiler
import com.android.tools.smali.dexlib2.builder.BuilderInstruction
import com.android.tools.smali.dexlib2.builder.BuilderOffsetInstruction
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction

data class RecordedEdit(
    val patchName: String,
    val definingClass: String,
    val methodName: String,
    val parameterTypes: List<String>,
    val returnType: String,
    val op: String,
    val index: Int,
    val smali: String,
)

object EditRecorder {
    @Volatile
    var currentPatchName: String = "<init>"
    val edits = mutableListOf<RecordedEdit>()

    fun record(method: MutableMethod, op: String, index: Int, smali: String) {
        method.wasMutated = true
        edits += RecordedEdit(
            patchName = currentPatchName,
            definingClass = method.definingClass,
            methodName = method.name,
            parameterTypes = method.parameterTypes.toList(),
            returnType = method.returnType,
            op = op,
            index = index,
            smali = smali,
        )
    }
}

object InstructionExtensions {
    val Method.instructions: List<Instruction>
        get() = implementation?.instructions?.toList() ?: emptyList()

    fun Method.getInstruction(index: Int): Instruction = instructions[index]

    @JvmName("getInstructionTyped")
    inline fun <reified T : Instruction> Method.getInstruction(index: Int): T =
        instructions[index] as T

    fun MutableMethod.addInstruction(index: Int, smaliInstruction: String) {
        val impl = implementation ?: throw IllegalStateException("$definingClass->$name has no implementation")
        SmaliCompiler.addInstructions(this, impl, index, smaliInstruction, emptyList())
        EditRecorder.record(this, "addInstruction", index, smaliInstruction)
    }

    fun MutableMethod.addInstruction(index: Int, instruction: Instruction) {
        val impl = implementation ?: throw IllegalStateException("$definingClass->$name has no implementation")
        val cloned = if (instruction is BuilderOffsetInstruction) {
            val targetIdx = instruction.target.location.index
            val targetLabel = impl.newLabelForIndex(targetIdx)
            SmaliCompiler.cloneInstruction(instruction) { targetLabel }
        } else {
            SmaliCompiler.cloneInstruction(instruction) {
                throw IllegalStateException("Unexpected branch target cloning $instruction")
            }
        }
        impl.addInstruction(index, cloned)
        EditRecorder.record(this, "addInstructionObj", index, instruction.opcode.name)
    }

    fun MutableMethod.addInstruction(smaliInstruction: String) {
        val impl = implementation ?: throw IllegalStateException("$definingClass->$name has no implementation")
        addInstruction(impl.instructions.size, smaliInstruction)
    }

    fun MutableMethod.addInstructions(
        index: Int,
        smaliInstructions: String,
        externalLabels: List<ExternalLabel> = emptyList(),
    ) {
        val impl = implementation ?: throw IllegalStateException("$definingClass->$name has no implementation")
        SmaliCompiler.addInstructions(this, impl, index, smaliInstructions, externalLabels)
        EditRecorder.record(this, "addInstructions", index, smaliInstructions)
    }

    fun MutableMethod.addInstructions(smaliInstructions: String) {
        val impl = implementation ?: throw IllegalStateException("$definingClass->$name has no implementation")
        addInstructions(impl.instructions.size, smaliInstructions, emptyList())
    }

    fun MutableMethod.addInstructionsWithLabels(
        index: Int,
        smaliInstructions: String,
        vararg externalLabels: ExternalLabel,
    ) {
        val impl = implementation ?: throw IllegalStateException("$definingClass->$name has no implementation")
        SmaliCompiler.addInstructions(this, impl, index, smaliInstructions, externalLabels.toList())
        EditRecorder.record(this, "addInstructionsWithLabels", index, smaliInstructions)
    }

    fun MutableMethod.replaceInstruction(index: Int, smaliInstruction: String) {
        val impl = implementation ?: throw IllegalStateException("$definingClass->$name has no implementation")
        SmaliCompiler.replaceInstruction(this, impl, index, smaliInstruction)
        EditRecorder.record(this, "replaceInstruction", index, smaliInstruction)
    }

    fun MutableMethod.replaceInstruction(index: Int, instruction: Instruction) {
        val impl = implementation ?: throw IllegalStateException("$definingClass->$name has no implementation")
        val cloned = if (instruction is BuilderOffsetInstruction) {
            val targetIdx = instruction.target.location.index
            val targetLabel = impl.newLabelForIndex(targetIdx)
            SmaliCompiler.cloneInstruction(instruction) { targetLabel }
        } else {
            SmaliCompiler.cloneInstruction(instruction) {
                throw IllegalStateException("Unexpected branch target cloning $instruction")
            }
        }
        impl.replaceInstruction(index, cloned)
        EditRecorder.record(this, "replaceInstructionObj", index, instruction.opcode.name)
    }

    fun MutableMethod.removeInstruction(index: Int) {
        val impl = implementation ?: throw IllegalStateException("$definingClass->$name has no implementation")
        impl.removeInstruction(index)
        EditRecorder.record(this, "removeInstruction", index, "")
    }

    fun MutableMethod.removeInstructions(index: Int, count: Int) {
        for (i in 0 until count) {
            removeInstruction(index)
        }
    }
}
