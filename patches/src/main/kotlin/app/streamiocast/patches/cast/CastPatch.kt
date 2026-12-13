package app.streamiocast.patches.cast

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.util.addInstructionsAtControlFlowLabel
import app.morphe.patcher.util.returnEarly
import app.streamiocast.patches.shared.Constants.COMPATIBILITY_STREMIO
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction

internal const val EXTENSION_PACKAGE = "app/streamiocast/extension"
internal const val EXTENSION_CAST_HOOK = "L$EXTENSION_PACKAGE/CastHook;"
internal const val EXTENSION_CAST_CONFIG = "L$EXTENSION_PACKAGE/CastConfig;"
internal const val EXTENSION_LIBRARY_RESOURCES = "L$EXTENSION_PACKAGE/LibraryResources;"
internal const val EXTENSION_CAST_ACTIVITY_NAME = "app.streamiocast.extension.CastActivity"
internal const val EXTENSION_CAST_OPTIONS_PROVIDER_NAME = "app.streamiocast.extension.CastOptionsProvider"

private val R_CLASS = Regex("""^L(.+)/R\$([a-z]+);$""")

/** R classes of the app before the extension is merged. Filled by [appRClassesPatch]. */
private val appRClasses = HashSet<String>()

/**
 * Runs before the extension is merged (the extension of a patch is merged right before it runs,
 * after its dependencies), so it sees only the app's own R classes.
 */
private val appRClassesPatch = patch {
    execute {
        appRClasses.clear()
        classDefForEach { if (R_CLASS.matches(it.type)) appRClasses += it.type }
    }
}

@Suppress("unused")
val castPatch = patch(
    name = "Cast to Chromecast",
    description = "Casts videos to a Chromecast instead of opening an external player. " +
        "Turn on \"Play in external player\" in Stremio's settings to use it.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_STREMIO)

    dependsOn(appRClassesPatch, castResourcesPatch)

    extendWith("extensions/extension.mpe")

    val receiverId by stringOption(
        key = "receiverId",
        default = "C0CAF481",
        values = mapOf(
            "Stremio receiver" to "C0CAF481",
            "Default Media Receiver" to "CC1AD845",
        ),
        title = "Receiver app ID",
        description = "The Cast receiver app that plays the video on the Chromecast. " +
            "Stremio's receiver shows subtitles; the Default Media Receiver is Google's generic player.",
        required = true,
    ) { it != null && it.matches(Regex("[0-9A-F]{8}")) }

    execute {
        // 1. Send the external player intent to CastActivity.
        ExternalPlayerIntentFingerprint.method.apply {
            val returns = implementation!!.instructions.withIndex()
                .filter { it.value.opcode == Opcode.RETURN_OBJECT }
                .map { it.index }
            if (returns.isEmpty()) throw PatchException("No return-object in the external player contract")

            returns.asReversed().forEach { index ->
                val register = getInstruction<OneRegisterInstruction>(index).registerA
                addInstructionsAtControlFlowLabel(
                    index,
                    """
                        invoke-static { v$register }, $EXTENSION_CAST_HOOK->wrap(Landroid/content/Intent;)Landroid/content/Intent;
                        move-result-object v$register
                    """,
                )
            }

            val contextRegister = if (AccessFlags.STATIC.isSet(accessFlags)) "p0" else "p1"
            addInstructions(
                0,
                "invoke-static { $contextRegister }, $EXTENSION_CAST_HOOK->onCreateIntent(Landroid/content/Context;)V",
            )
        }

        // 2. Receiver app id.
        CastConfigReceiverIdFingerprint.method.returnEarly(receiverId!!)

        // 3. R classes that came with the extension, for LibraryResources to remap at runtime.
        val extensionRClasses = ArrayList<String>()
        classDefForEach { classDef ->
            if (classDef.type !in appRClasses && R_CLASS.matches(classDef.type)) {
                extensionRClasses += classDef.type.substring(1, classDef.type.length - 1).replace('/', '.')
            }
        }
        LibraryResourcesRClassNamesFingerprint.method.returnEarly(extensionRClasses.sorted().joinToString(","))
    }
}
