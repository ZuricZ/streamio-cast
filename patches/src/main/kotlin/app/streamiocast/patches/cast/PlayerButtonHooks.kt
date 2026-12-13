package app.streamiocast.patches.cast

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.addInstructionsAtControlFlowLabel
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import java.util.logging.Logger

internal const val EXTENSION_CAST_BUTTON = "L$EXTENSION_PACKAGE/CastButton;"
internal const val EXTENSION_PLAYER_HOOK = "L$EXTENSION_PACKAGE/PlayerHook;"

/**
 * Hooks for the cast button over Stremio's player (CastButton in the extension). They use names
 * that obfuscation does not change: the Application class named in the manifest, and the player
 * libraries' classes that native code calls by name. Which player library Stremio 2.7.0 uses has
 * not been checked on the real APK, so each hook applies only if its library is there, and the
 * log says which were found.
 */
internal object PlayerButtonHooks {
    private val logger = Logger.getLogger(PlayerButtonHooks::class.java.name)

    /** @return The mpv binding class name if mpv was hooked, for CastConfig.mpvLibClass(). */
    fun apply(appTypes: Set<String>): String? {
        val applicationHooked = hookApplication()
        val vlc = hookVlc()
        val (mpvClass, mpvSites, media3) = hookMpv(appTypes)

        val players = listOfNotNull(
            "libVLC".takeIf { vlc > 0 },
            "mpv".takeIf { mpvSites > 0 },
        )
        when {
            !applicationHooked -> logger.warning("Cast button: no Application class in the manifest, so no button in the player")
            players.isEmpty() -> logger.warning(
                "Cast button: no supported player library found (libVLC, mpv)" +
                    (if (media3) "; the app uses media3 ExoPlayer, which is not supported yet" else "") +
                    ". Casting still works through \"Play in external player\".",
            )
            else -> logger.info("Cast button: hooked ${players.joinToString()}" + if (media3) " (media3 ExoPlayer is also present, not hooked)" else "")
        }
        return mpvClass?.takeIf { mpvSites > 0 }?.let { it.substring(1, it.length - 1).replace('/', '.') }
    }

    private fun hookApplication(): Boolean {
        val type = applicationClassType ?: return false
        classDefByOrNull(type) ?: return false.also { logger.warning("Cast button: $type is not in the dex files") }
        val application = mutableClassDefBy(type)
        val call = "invoke-static/range { p0 .. p0 }, $EXTENSION_CAST_BUTTON->onApplicationCreate(Landroid/app/Application;)V"
        val onCreate = application.methods.firstOrNull { it.name == "onCreate" && it.parameterTypes.isEmpty() && it.returnType == "V" }
        if (onCreate?.implementation != null) {
            onCreate.addInstructions(0, call)
        } else {
            val method = ImmutableMethod(
                type, "onCreate", emptyList(), "V", AccessFlags.PUBLIC.value, null, null,
                MutableMethodImplementation(1),
            ).toMutable()
            method.addInstructions(
                0,
                """
                    invoke-super { p0 }, ${application.superclass}->onCreate()V
                    $call
                    return-void
                """,
            )
            application.methods += method
        }
        return true
    }

    /** org.videolan.libvlc.MediaPlayer: setMedia(IMedia) and MediaPlayer(IMedia). */
    private fun hookVlc(): Int {
        val type = "Lorg/videolan/libvlc/MediaPlayer;"
        classDefByOrNull(type) ?: return 0
        val player = mutableClassDefBy(type)
        val call = "invoke-static/range { p0 .. p1 }, $EXTENSION_PLAYER_HOOK->onVlcMedia(Ljava/lang/Object;Ljava/lang/Object;)V"
        var hooked = 0
        player.methods.filter { it.parameterTypes.size == 1 && isMediaType(it.parameterTypes[0].toString()) }.forEach { method ->
            if (method.implementation == null || AccessFlags.STATIC.isSet(method.accessFlags)) return@forEach
            when (method.name) {
                "setMedia" -> {
                    method.addInstructions(0, call)
                    hooked++
                }
                "<init>" -> {
                    // After super(): p0 is initialized at each return. Only if p1 still holds the media.
                    if (writesRegister(method, method.implementation!!.registerCount - 1)) return@forEach
                    method.instructions.withIndex().filter { it.value.opcode == Opcode.RETURN_VOID }
                        .map { it.index }.asReversed()
                        .forEach { method.addInstructionsAtControlFlowLabel(it, call) }
                    hooked++
                }
            }
        }
        if (hooked == 0) logger.warning("Cast button: libVLC is present but MediaPlayer.setMedia was not found")
        return hooked
    }

    private fun isMediaType(type: String) =
        type.startsWith("Lorg/videolan/libvlc/") && (type.endsWith("/IMedia;") || type.endsWith("/Media;"))

    private fun writesRegister(method: Method, register: Int) = method.implementation!!.instructions.any {
        it.opcode.setsRegister() && it is OneRegisterInstruction && it.registerA == register
    }

    private data class MpvResult(val mpvClass: String?, val sites: Int, val media3: Boolean)

    /** Call sites of the mpv binding's static (in mpv-android native) command(String[]) and destroy(). */
    private fun hookMpv(appTypes: Set<String>): MpvResult {
        var mpvClass: String? = null
        var media3 = false
        val sites = ArrayList<Triple<String, String, Int>>() // class, method key, instruction index

        classDefForEach { classDef ->
            if (classDef.type !in appTypes) return@classDefForEach
            if (mpvClass == null && classDef.type.endsWith("/MPVLib;") && classDef.methods.any {
                    it.name == "command" && it.parameterTypes.map(CharSequence::toString) == listOf("[Ljava/lang/String;") &&
                        AccessFlags.STATIC.isSet(it.accessFlags)
                }
            ) {
                mpvClass = classDef.type
            }
            for (method in classDef.methods) {
                val instructions = method.implementation?.instructions ?: continue
                instructions.forEachIndexed { index, instruction ->
                    when (val reference = (instruction as? ReferenceInstruction)?.reference) {
                        is StringReference -> if (!media3 && reference.string.startsWith("AndroidXMedia3/")) media3 = true
                        is MethodReference -> if (reference.definingClass.endsWith("/MPVLib;") && isMpvCall(reference)) {
                            sites += Triple(classDef.type, key(method), index)
                        }
                    }
                }
            }
        }
        val mpv = mpvClass ?: return MpvResult(null, 0, media3)

        var hooked = 0
        sites.filter { it.first != mpv }.groupBy { it.first to it.second }.forEach { (where, inMethod) ->
            val method = mutableClassDefBy(where.first).methods.first { key(it) == where.second }
            inMethod.map { it.third }.sortedDescending().forEach { index ->
                val instruction = method.instructions[index]
                val reference = (instruction as ReferenceInstruction).reference as MethodReference
                if (reference.definingClass != mpv) return@forEach
                val hook = if (reference.name == "command") {
                    val register = when (instruction) {
                        is FiveRegisterInstruction -> instruction.registerC
                        is RegisterRangeInstruction -> instruction.startRegister
                        else -> return@forEach
                    }
                    "invoke-static/range { v$register .. v$register }, $EXTENSION_PLAYER_HOOK->onMpvCommand([Ljava/lang/String;)V"
                } else {
                    "invoke-static { }, $EXTENSION_PLAYER_HOOK->onMpvDestroy()V"
                }
                method.addInstructionsAtControlFlowLabel(index, hook)
                hooked++
            }
        }
        return MpvResult(mpv, hooked, media3)
    }

    private fun isMpvCall(reference: MethodReference) =
        (reference.name == "command" && reference.parameterTypes.map(CharSequence::toString) == listOf("[Ljava/lang/String;")) ||
            (reference.name == "destroy" && reference.parameterTypes.isEmpty())

    private fun key(method: Method) = method.name + method.parameterTypes.joinToString("", "(", ")") + method.returnType
}
