package app.streamiocast.patches.cast

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.validate
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableField.Companion.toMutable
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Field
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import java.io.BufferedInputStream
import java.util.logging.Logger

/**
 * Classes that are both in the app and in the extension.
 *
 * Morphe keeps the app's class and drops the extension's copy whole, including members the app's
 * copy lacks because R8 removed what the app does not use. Extension code that uses such a member
 * would fail at runtime with NoSuchMethodError or NoSuchFieldError.
 *
 * [fix] adds the missing members to the app's class when that is safe: the class has the same
 * superclass in both, and every member of the app's copy is in the extension's copy with the same
 * signature (so R8 did not rename or change any of them, and the added code uses the same fields
 * as the app's code). Members are added for the whole class, and again for classes that the added
 * code needs, until nothing more is missing. What cannot be fixed this way is logged.
 */
internal object SharedClasses {
    private val logger = Logger.getLogger(SharedClasses::class.java.name)

    /** Name of the extension's static initializer when the app's class has its own. */
    private const val EXTENSION_CLINIT = "streamiocast\$clinit"

    /** A member reference from extension code that the app's copy of its class does not have. */
    data class Missing(val fromClass: String, val member: String)

    data class Result(val mergedClasses: List<String>, val remaining: List<Missing>)

    fun fix(appTypes: Set<String>, extensionResource: String): Result {
        val stream = SharedClasses::class.java.getResourceAsStream(extensionResource) ?: run {
            logger.warning("Shared class check skipped: $extensionResource not found")
            return Result(emptyList(), emptyList())
        }
        val extension = BufferedInputStream(stream).use { DexBackedDexFile.fromInputStream(Opcodes.getDefault(), it) }
        val extensionClasses = extension.classes.associateBy { it.type }

        // Code that runs: the extension's own classes, and members added to app classes.
        val code = ArrayList<Pair<String, Method>>()
        extension.classes.filter { it.type !in appTypes }.forEach { c -> c.methods.forEach { code += c.type to it } }

        val added = HashMap<String, MutableSet<String>>()
        val merged = ArrayList<String>()
        val refused = HashSet<String>()
        var scanFrom = 0
        while (true) {
            val missing = scan(code, scanFrom, appTypes, added)
            scanFrom = code.size
            val toMerge = missing.mapNotNull { declaringClass(extensionClasses, it.member) }
                .filter { it in appTypes && it !in added && it !in refused }
                .toSortedSet()
            if (toMerge.isEmpty()) break
            for (type in toMerge) {
                val extensionClass = extensionClasses.getValue(type)
                val reason = unsafeReason(classDefByOrNull(type)!!, extensionClass)
                if (reason != null) {
                    refused += type
                    logger.info("Not adding members to $type: $reason")
                    continue
                }
                val addedMethods = merge(mutableClassDefBy(type), extensionClass)
                added[type] = addedMethods.map { memberKey(it) }.toMutableSet().apply {
                    extensionClass.fields.forEach { add(memberKey(it)) }
                }
                addedMethods.forEach { code += type to it }
                merged += type
            }
        }

        // Everything that runs, scanned again against the final classes.
        val remaining = scan(code, 0, appTypes, added)
        if (merged.isNotEmpty()) {
            logger.info("Added the extension's missing members to ${merged.size} app classes: ${merged.joinToString()}")
        }
        if (remaining.isNotEmpty()) {
            val members = remaining.map { it.member }.toSortedSet()
            logger.warning(
                "${members.size} members that extension code uses are still missing from the app's copy " +
                    "of their class (${remaining.size} call sites). They fail at runtime only if that code " +
                    "runs. First ones: " + members.take(20).joinToString(", "),
            )
            if (validate) {
                remaining.groupBy { it.member }.toSortedMap().forEach { (member, sites) ->
                    logger.info("Missing $member, used by ${sites.map { it.fromClass }.distinct().joinToString()}")
                }
            }
        }
        return Result(merged, remaining)
    }

    private fun scan(
        code: List<Pair<String, Method>>,
        from: Int,
        appTypes: Set<String>,
        added: Map<String, Set<String>>,
    ): List<Missing> {
        val missing = LinkedHashSet<Missing>()
        val resolved = HashMap<String, Boolean>()
        for (index in from until code.size) {
            val (fromClass, method) = code[index]
            val instructions = method.implementation?.instructions ?: continue
            for (instruction in instructions) {
                val reference = (instruction as? ReferenceInstruction)?.reference ?: continue
                val (owner, key) = when (reference) {
                    is MethodReference -> reference.definingClass to methodKey(reference)
                    is FieldReference -> reference.definingClass to fieldKey(reference)
                    else -> continue
                }
                if (owner !in appTypes) continue
                val found = resolved.getOrPut("$owner->$key") { hasMember(owner, key, added, HashSet()) }
                if (!found) missing += Missing(fromClass, "$owner->$key")
            }
        }
        return missing.toList()
    }

    /**
     * Whether [type] or a supertype declares [key]. A supertype outside the dex files (the Android
     * framework or the JDK) is assumed to have it, except Object, whose members are known.
     */
    private fun hasMember(type: String, key: String, added: Map<String, Set<String>>, seen: MutableSet<String>): Boolean {
        if (!seen.add(type)) return false
        if (type == "Ljava/lang/Object;") return key in OBJECT_MEMBERS
        if (added[type]?.contains(key) == true) return true
        val classDef = classDefByOrNull(type) ?: return true
        if (classDef.methods.any { memberKey(it) == key } || classDef.fields.any { memberKey(it) == key }) return true
        val supertypes = listOfNotNull(classDef.superclass) + classDef.interfaces
        return supertypes.any { hasMember(it, key, added, seen) }
    }

    /** The class in the extension's own hierarchy that declares the member `Owner;->key`. */
    private fun declaringClass(extensionClasses: Map<String, ClassDef>, member: String): String? {
        val owner = member.substringBefore("->")
        val key = member.substringAfter("->")
        val seen = HashSet<String>()
        fun find(type: String): String? {
            if (!seen.add(type)) return null
            val classDef = extensionClasses[type] ?: return null
            if (classDef.methods.any { memberKey(it) == key } || classDef.fields.any { memberKey(it) == key }) return type
            return (listOfNotNull(classDef.superclass) + classDef.interfaces).firstNotNullOfOrNull(::find)
        }
        return find(owner)
    }

    private fun unsafeReason(app: ClassDef, extension: ClassDef): String? {
        if (app.superclass != extension.superclass) {
            return "superclass ${app.superclass} in the app, ${extension.superclass} in the extension"
        }
        if (AccessFlags.INTERFACE.isSet(app.accessFlags) != AccessFlags.INTERFACE.isSet(extension.accessFlags)) {
            return "interface in one of them only"
        }
        val extensionMembers = (extension.methods.map(::memberKey) + extension.fields.map(::memberKey)).toSet()
        val foreign = (app.methods.map(::memberKey) + app.fields.map(::memberKey)).filter { it !in extensionMembers }
        if (foreign.isNotEmpty()) {
            return "the app's copy has members the extension's lacks (renamed or changed by R8), such as " +
                foreign.take(3).joinToString()
        }
        return null
    }

    /** Adds the extension's members that [app] lacks. Returns the added methods, as in the extension. */
    private fun merge(app: MutableClass, extension: ClassDef): List<Method> {
        val appKeys = (app.methods.map(::memberKey) + app.fields.map(::memberKey)).toSet()
        val appClinit = app.methods.firstOrNull { it.name == "<clinit>" }
        val extensionClinit = extension.methods.firstOrNull { it.name == "<clinit>" }

        // Static fields that the extension's initializer sets; with a renamed initializer they are
        // set outside <clinit>, so they must not be final.
        val initializedStatics = extensionClinit?.implementation?.instructions
            ?.filter { it.opcode.name.startsWith("sput") }
            ?.mapNotNull { ((it as ReferenceInstruction).reference as? FieldReference)?.takeIf { f -> f.definingClass == app.type }?.name }
            ?.toSet().orEmpty()

        extension.fields.filter { memberKey(it) !in appKeys }.forEach { field ->
            val flags = if (AccessFlags.STATIC.isSet(field.accessFlags) && field.name in initializedStatics) {
                field.accessFlags and AccessFlags.FINAL.value.inv()
            } else {
                field.accessFlags
            }
            app.fields += ImmutableField(
                app.type, field.name, field.type, flags, field.initialValue, field.annotations, field.hiddenApiRestrictions,
            ).toMutable()
        }

        val addedMethods = extension.methods.filter { memberKey(it) !in appKeys }.toMutableList()
        addedMethods.forEach { app.methods += it.toMutable() }

        // Both have a static initializer: run the extension's first, then the app's, so the app's
        // values win for the fields both have.
        if (appClinit != null && extensionClinit != null && initializedStatics.any { name ->
                extension.fields.any { it.name == name && memberKey(it) !in appKeys }
            }
        ) {
            val renamed = ImmutableMethod(
                app.type, EXTENSION_CLINIT, extensionClinit.parameters, extensionClinit.returnType,
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value or AccessFlags.SYNTHETIC.value,
                extensionClinit.annotations, extensionClinit.hiddenApiRestrictions, extensionClinit.implementation,
            )
            app.methods += renamed.toMutable()
            addedMethods += renamed
            appClinit.addInstructions(0, "invoke-static { }, ${app.type}->$EXTENSION_CLINIT()V")
        }

        val missingInterfaces = extension.interfaces.filter { it !in app.interfaces }
        if (missingInterfaces.isNotEmpty()) (app.interfaces as MutableList<String>) += missingInterfaces

        return addedMethods
    }

    private val OBJECT_MEMBERS = setOf(
        "<init>()V", "equals(Ljava/lang/Object;)Z", "hashCode()I", "toString()Ljava/lang/String;",
        "getClass()Ljava/lang/Class;", "clone()Ljava/lang/Object;", "finalize()V", "notify()V", "notifyAll()V",
        "wait()V", "wait(J)V", "wait(JI)V",
    )

    private fun memberKey(method: Method) = methodKey(method)
    private fun memberKey(field: Field) = fieldKey(field)

    private fun methodKey(method: MethodReference) =
        method.name + method.parameterTypes.joinToString("", "(", ")") + method.returnType

    private fun fieldKey(field: FieldReference) = field.name + ":" + field.type
}
