package app.streamiocast.patches.cast

import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.validate
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import java.io.BufferedInputStream
import java.util.logging.Logger

/**
 * When a class is both in the app and in the extension, Morphe keeps the app's class and drops the
 * extension's copy, including members the app's copy lacks (R8 removes members the app does not
 * use). Extension code that calls such a member fails at runtime with NoSuchMethodError or
 * NoSuchFieldError, but only when that code path runs.
 *
 * This lists those calls at patch time. It does not fail the patch: many hits are in library code
 * that the Cast path never reaches, and the list is a guide for testing.
 */
internal object SharedClassCheck {
    private val logger = Logger.getLogger(SharedClassCheck::class.java.name)

    /** A member reference from the extension that the app's copy of its class does not have. */
    data class Missing(val fromClass: String, val member: String)

    fun run(appTypes: Set<String>, extensionResource: String): List<Missing> {
        val stream = SharedClassCheck::class.java.getResourceAsStream(extensionResource) ?: run {
            logger.warning("Shared class check skipped: $extensionResource not found")
            return emptyList()
        }
        val extension = BufferedInputStream(stream).use { DexBackedDexFile.fromInputStream(Opcodes.getDefault(), it) }

        val missing = LinkedHashSet<Missing>()
        val resolved = HashMap<String, Boolean>()
        for (classDef in extension.classes) {
            // The extension's copy of a shared class is dropped, so only its own classes run.
            if (classDef.type in appTypes) continue
            for (method in classDef.methods) {
                val instructions = method.implementation?.instructions ?: continue
                for (instruction in instructions) {
                    val reference = (instruction as? ReferenceInstruction)?.reference ?: continue
                    val (owner, key) = when (reference) {
                        is MethodReference -> reference.definingClass to methodKey(reference)
                        is FieldReference -> reference.definingClass to fieldKey(reference)
                        else -> continue
                    }
                    if (owner !in appTypes) continue
                    val found = resolved.getOrPut("$owner->$key") { hasMember(owner, key, HashSet()) }
                    if (!found) missing += Missing(classDef.type, "$owner->$key")
                }
            }
        }

        if (missing.isNotEmpty()) {
            val members = missing.map { it.member }.toSortedSet()
            logger.warning(
                "${members.size} members that extension code uses are missing from the app's copy of " +
                    "their class (${missing.size} call sites). They fail at runtime only if that code runs. " +
                    "First ones: " + members.take(20).joinToString(", "),
            )
            if (validate) {
                missing.groupBy { it.member }.toSortedMap().forEach { (member, sites) ->
                    logger.info("Missing $member, used by ${sites.joinToString { it.fromClass }}")
                }
            }
        }
        return missing.toList()
    }

    /**
     * Whether [type] or a supertype declares [key]. A supertype outside the dex files (the Android
     * framework or the JDK) is assumed to have it, except Object, whose members are known.
     */
    private fun hasMember(type: String, key: String, seen: MutableSet<String>): Boolean {
        if (!seen.add(type)) return false
        if (type == "Ljava/lang/Object;") return key in OBJECT_MEMBERS
        val classDef: ClassDef = classDefByOrNull(type) ?: return true
        val declared = if ('(' in key) classDef.methods.any { methodKey(it) == key } else classDef.fields.any { fieldKey(it) == key }
        if (declared) return true
        val supertypes = listOfNotNull(classDef.superclass) + classDef.interfaces
        return supertypes.any { hasMember(it, key, seen) }
    }

    private val OBJECT_MEMBERS = setOf(
        "<init>()V", "equals(Ljava/lang/Object;)Z", "hashCode()I", "toString()Ljava/lang/String;",
        "getClass()Ljava/lang/Class;", "clone()Ljava/lang/Object;", "finalize()V", "notify()V", "notifyAll()V",
        "wait()V", "wait(J)V", "wait(JI)V",
    )

    private fun methodKey(method: MethodReference) =
        method.name + method.parameterTypes.joinToString("", "(", ")") + method.returnType

    private fun fieldKey(field: FieldReference) = field.name + ":" + field.type
}
