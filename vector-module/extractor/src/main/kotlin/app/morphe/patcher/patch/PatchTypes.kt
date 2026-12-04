package app.morphe.patcher.patch

import java.io.Closeable
import java.io.File
import org.w3c.dom.Document

class PatchException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

enum class ApkFileType { APK, APKS, XAPK, APKM }

enum class SupportedAbi { ARM64_V8A, ARMEABI_V7A, X86, X86_64 }

data class AppTarget(
    val version: String? = null,
    val isExperimental: Boolean = false,
    val versionCodes: Map<SupportedAbi, Int> = emptyMap(),
    val minSdk: Int? = null,
)

data class Compatibility(
    val name: String,
    val packageName: String,
    val apkFileType: ApkFileType = ApkFileType.APK,
    val appIconColor: Int = 0,
    val signatures: Set<String> = emptySet(),
    val targets: List<AppTarget> = emptyList(),
)

open class Option<T>(
    val key: String,
    var value: T?,
    val default: T?,
    val title: String? = null,
    val description: String? = null,
    val required: Boolean = false,
) {
    operator fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): T? = value
    operator fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, newValue: T?) {
        value = newValue
    }
}

sealed class Patch(
    val name: String?,
    val description: String?,
    val use: Boolean,
    val dependencies: Set<Patch>,
    val compatiblePackages: List<Compatibility>,
    val category: String?,
)

class BytecodePatch(
    name: String?,
    description: String?,
    use: Boolean,
    dependencies: Set<Patch>,
    compatiblePackages: List<Compatibility>,
    category: String?,
    val extensions: List<String>,
    val executeBlock: (BytecodePatchContext.() -> Unit)?,
    val finalizeBlock: (BytecodePatchContext.() -> Unit)?,
) : Patch(name, description, use, dependencies, compatiblePackages, category)

class ResourcePatch(
    name: String?,
    description: String?,
    use: Boolean,
    dependencies: Set<Patch>,
    compatiblePackages: List<Compatibility>,
    category: String?,
    val executeBlock: (ResourcePatchContext.() -> Unit)?,
    val finalizeBlock: (ResourcePatchContext.() -> Unit)?,
) : Patch(name, description, use, dependencies, compatiblePackages, category)

open class PatchBuilder {
    val dependencies = LinkedHashSet<Patch>()
    val compatiblePackages = mutableListOf<Compatibility>()
    var categoryName: String? = null
    val options = mutableListOf<Option<*>>()

    fun dependsOn(vararg patches: Patch) {
        dependencies.addAll(patches)
    }

    fun compatibleWith(vararg packages: Compatibility) {
        compatiblePackages.addAll(packages)
    }

    fun category(name: String) {
        categoryName = name
    }

    operator fun <T> Option<T>.invoke(): Option<T> {
        options += this
        return this
    }
}

class BytecodePatchBuilder : PatchBuilder() {
    val extensions = mutableListOf<String>()
    var executeBlock: (BytecodePatchContext.() -> Unit)? = null
    var finalizeBlock: (BytecodePatchContext.() -> Unit)? = null

    fun extendWith(extensionName: String) {
        extensions += extensionName
    }

    fun execute(block: BytecodePatchContext.() -> Unit) {
        executeBlock = block
    }

    fun finalize(block: BytecodePatchContext.() -> Unit) {
        finalizeBlock = block
    }
}

class ResourcePatchBuilder : PatchBuilder() {
    var executeBlock: (ResourcePatchContext.() -> Unit)? = null
    var finalizeBlock: (ResourcePatchContext.() -> Unit)? = null

    fun execute(block: ResourcePatchContext.() -> Unit) {
        executeBlock = block
    }

    fun finalize(block: ResourcePatchContext.() -> Unit) {
        finalizeBlock = block
    }
}

fun bytecodePatch(
    name: String? = null,
    description: String? = null,
    default: Boolean = true,
    block: BytecodePatchBuilder.() -> Unit,
): BytecodePatch {
    val builder = BytecodePatchBuilder().apply(block)
    return BytecodePatch(
        name = name,
        description = description,
        use = default,
        dependencies = builder.dependencies,
        compatiblePackages = builder.compatiblePackages,
        category = builder.categoryName,
        extensions = builder.extensions,
        executeBlock = builder.executeBlock,
        finalizeBlock = builder.finalizeBlock,
    )
}

fun resourcePatch(
    name: String? = null,
    description: String? = null,
    default: Boolean = true,
    block: ResourcePatchBuilder.() -> Unit,
): ResourcePatch {
    val builder = ResourcePatchBuilder().apply(block)
    return ResourcePatch(
        name = name,
        description = description,
        use = default,
        dependencies = builder.dependencies,
        compatiblePackages = builder.compatiblePackages,
        category = builder.categoryName,
        executeBlock = builder.executeBlock,
        finalizeBlock = builder.finalizeBlock,
    )
}

fun booleanOption(
    key: String,
    default: Boolean? = null,
    values: Map<String, Boolean?>? = null,
    title: String? = null,
    description: String? = null,
    required: Boolean = false,
    validator: (Boolean?) -> Boolean = { true },
): Option<Boolean> = Option(key, default, default, title, description, required)

fun stringOption(
    key: String,
    default: String? = null,
    values: Map<String, String?>? = null,
    title: String? = null,
    description: String? = null,
    required: Boolean = false,
    validator: (String?) -> Boolean = { true },
): Option<String> = Option(key, default, default, title, description, required)

fun loadPatchesFromJar(files: Set<File>): Set<Patch> = emptySet()

interface DocumentFile : Document, Closeable

data class PackageMetadata(
    val packageName: String = "com.instagram.android",
    val versionName: String = "458.0.0.0.152",
    val versionCode: String = "386413744",
)

class ResourcePatchContext(
    private val workDir: File,
    val packageMetadata: PackageMetadata = PackageMetadata(),
) {
    operator fun get(path: String): File = File(workDir, path)
    fun decode(vararg paths: String) {}
    fun document(path: String): DocumentFile = throw PatchException("Resource document editing not executed in bytecode extractor: $path")
    fun document(file: File): DocumentFile = throw PatchException("Resource document editing not executed in bytecode extractor: $file")
}
