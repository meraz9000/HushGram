package app.morphe.patcher.util.proxy.mutableTypes

import com.android.tools.smali.dexlib2.HiddenApiRestriction
import com.android.tools.smali.dexlib2.base.reference.BaseFieldReference
import com.android.tools.smali.dexlib2.base.reference.BaseMethodReference
import com.android.tools.smali.dexlib2.base.reference.BaseTypeReference
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Field
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.MethodImplementation
import com.android.tools.smali.dexlib2.iface.MethodParameter
import com.android.tools.smali.dexlib2.iface.value.EncodedValue
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

class MutableField(field: Field) : BaseFieldReference(), Field {
    private var definingClassValue: String = field.definingClass
    private var nameValue: String = field.name
    private var typeValue: String = field.type
    var accessFlagsValue: Int = field.accessFlags
    var initialValueValue: EncodedValue? = field.initialValue
    val annotationsList: MutableSet<Annotation> = field.annotations.toMutableSet()
    val hiddenApiRestrictionsSet: MutableSet<HiddenApiRestriction> = field.hiddenApiRestrictions.toMutableSet()

    override fun getDefiningClass(): String = definingClassValue
    override fun getName(): String = nameValue
    override fun getType(): String = typeValue
    override fun getAccessFlags(): Int = accessFlagsValue
    fun setAccessFlags(flags: Int) { accessFlagsValue = flags }
    override fun getInitialValue(): EncodedValue? = initialValueValue
    override fun getAnnotations(): MutableSet<Annotation> = annotationsList
    override fun getHiddenApiRestrictions(): MutableSet<HiddenApiRestriction> = hiddenApiRestrictionsSet

    companion object {
        fun Field.toMutable(): MutableField = if (this is MutableField) this else MutableField(this)
    }
}

class MutableMethod(method: Method) : BaseMethodReference(), Method {
    private val definingClassValue: String = method.definingClass
    private val nameValue: String = method.name
    private val returnTypeValue: String = method.returnType
    private val parametersList: MutableList<MethodParameter> = method.parameters.map {
        ImmutableMethodParameter.of(it)
    }.toMutableList()
    private val parameterTypesList: MutableList<String> = method.parameterTypes.map { it.toString() }.toMutableList()
    private var accessFlagsValue: Int = method.accessFlags
    private val annotationsList: MutableSet<Annotation> = method.annotations.toMutableSet()
    private val hiddenApiRestrictionsSet: MutableSet<HiddenApiRestriction> = method.hiddenApiRestrictions.toMutableSet()
    private var implementationValue: MutableMethodImplementation? =
        method.implementation?.let {
            if (it is MutableMethodImplementation) it else MutableMethodImplementation(it)
        }

    /** Snapshot of the original immutable implementation before any patch mutated this method. */
    val originalImplementation: MethodImplementation? = method.implementation
    var wasMutated: Boolean = false

    override fun getDefiningClass(): String = definingClassValue
    override fun getName(): String = nameValue
    override fun getReturnType(): String = returnTypeValue
    override fun getParameters(): MutableList<MethodParameter> = parametersList
    override fun getParameterTypes(): MutableList<String> = parameterTypesList
    override fun getAccessFlags(): Int = accessFlagsValue
    fun setAccessFlags(flags: Int) {
        accessFlagsValue = flags
        wasMutated = true
    }
    override fun getAnnotations(): MutableSet<Annotation> = annotationsList
    override fun getHiddenApiRestrictions(): MutableSet<HiddenApiRestriction> = hiddenApiRestrictionsSet
    override fun getImplementation(): MutableMethodImplementation? = implementationValue
    fun setImplementation(impl: MutableMethodImplementation?) {
        implementationValue = impl
        wasMutated = true
    }

    companion object {
        fun Method.toMutable(): MutableMethod = if (this is MutableMethod) this else MutableMethod(this)
    }
}

class MutableClass(classDef: ClassDef) : BaseTypeReference(), ClassDef {
    private val typeValue: String = classDef.type
    private var accessFlagsValue: Int = classDef.accessFlags
    private var superclassValue: String? = classDef.superclass
    private val interfacesList: MutableList<String> = classDef.interfaces.toMutableList()
    private var sourceFileValue: String? = classDef.sourceFile
    private val annotationsList: MutableSet<Annotation> = classDef.annotations.toMutableSet()
    val fieldsList: MutableList<MutableField> = classDef.fields.map { MutableField(it) }.toMutableList()
    val methodsList: MutableList<MutableMethod> = classDef.methods.map { MutableMethod(it) }.toMutableList()

    override fun getType(): String = typeValue
    override fun getAccessFlags(): Int = accessFlagsValue
    fun setAccessFlags(flags: Int) { accessFlagsValue = flags }
    override fun getSuperclass(): String? = superclassValue
    fun setSuperclass(s: String?) { superclassValue = s }
    fun setSuperClass(s: String?) { superclassValue = s }
    override fun getInterfaces(): MutableList<String> = interfacesList
    override fun getSourceFile(): String? = sourceFileValue
    override fun getAnnotations(): MutableSet<Annotation> = annotationsList

    override fun getFields(): MutableList<MutableField> = fieldsList
    private val staticFieldsBacking: MutableSet<MutableField> = object : AbstractMutableSet<MutableField>() {
        override val size: Int get() = fieldsList.count { (it.accessFlags and 0x8) != 0 }
        override fun add(element: MutableField): Boolean = fieldsList.add(element)
        override fun iterator(): MutableIterator<MutableField> =
            fieldsList.filter { (it.accessFlags and 0x8) != 0 }.toMutableList().iterator()
    }
    override fun getStaticFields(): MutableSet<MutableField> = staticFieldsBacking
    override fun getInstanceFields(): MutableList<MutableField> =
        fieldsList.filter { (it.accessFlags and 0x8) == 0 }.toMutableList()

    override fun getMethods(): MutableList<MutableMethod> = methodsList
    override fun getDirectMethods(): Iterable<MutableMethod> = methodsList.filter { isDirect(it.accessFlags) }
    override fun getVirtualMethods(): Iterable<MutableMethod> = methodsList.filter { !isDirect(it.accessFlags) }

    private fun isDirect(flags: Int): Boolean =
        (flags and (0x8 or 0x2 or 0x10000)) != 0 // STATIC | PRIVATE | CONSTRUCTOR
}
