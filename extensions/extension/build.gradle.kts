import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.rewriter.DexRewriter
import com.android.tools.smali.dexlib2.rewriter.Rewriter
import com.android.tools.smali.dexlib2.rewriter.RewriterModule
import com.android.tools.smali.dexlib2.rewriter.Rewriters
import com.android.tools.smali.dexlib2.writer.io.FileDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool

buildscript {
    repositories {
        maven("https://jitpack.io")
        mavenCentral()
        google()
    }
    dependencies {
        // The patcher's own dexlib2.
        classpath("com.github.MorpheApp.smali:smali-dexlib2:a68ae1212f")
    }
}

extension {
    name = "extensions/extension.mpe"
}

android {
    namespace = "app.streamiocast.extension"

    // Stremio 2.7.0 needs API 29; the Morphe plugin's default of 23 is below what Cast 23 needs (24).
    defaultConfig {
        minSdk = 29
    }
}

dependencies {
    // Bundled into the extension dex. Their Android resources are not merged by Morphe:
    // the castResourcesPatch adds the value resources and LibraryResources remaps the ids at runtime.
    implementation("com.google.android.gms:play-services-cast-framework:23.0.0")
    implementation("androidx.mediarouter:mediarouter:1.9.0")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

/*
 * Morphe drops an extension class when the app has a class of the same name, and the app's copy is
 * shrunk and often renamed inside by R8. So the bundled libraries' classes get their own names:
 * `androidx/core/graphics/drawable/IconCompat` becomes `IconCompat$$sc` in the same package (package
 * private access keeps working). Strings are not changed, so Binder descriptors and resource names
 * stay as they are.
 *
 * Kept as they are: the extension's own classes; the Cast classes (the app has none, and Play
 * services refers to some by name); R classes (LibraryResources reads the type from the name);
 * android.support (Parcelables that cross processes by name); classes with native methods; classes
 * marked for reflection (@Keep, @KeepName, @DynamiteApi, ...); and classes whose name appears as a
 * string in the dex (looked up by name).
 */
val relocationSuffix = "\$\$sc"

fun keepsName(classDef: ClassDef, namedInStrings: Set<String>): Boolean {
    val type = classDef.type
    if (type.startsWith("Lapp/streamiocast/")) return true
    if (type.startsWith("Lcom/google/android/gms/cast/")) return true
    if (type.startsWith("Lcom/google/android/gms/internal/cast")) return true
    if (type.startsWith("Lcom/google/android/gms/dynamite/descriptors/")) return true
    if (type.startsWith("Landroid/support/")) return true
    if (Regex("""/R(\$[a-zA-Z]+)?;$""").containsMatchIn(type)) return true
    if (classDef.methods.any { com.android.tools.smali.dexlib2.AccessFlags.NATIVE.isSet(it.accessFlags) }) return true
    val reflection = classDef.annotations.any { annotation ->
        annotation.type == "Landroidx/annotation/Keep;" ||
            annotation.type.startsWith("Lcom/google/android/gms/common/annotation/") ||
            annotation.type == "Lcom/google/android/gms/common/util/DynamiteApi;" ||
            annotation.type == "Lcom/google/android/gms/common/util/RetainForClient;"
    }
    if (reflection) return true
    // Outer classes count too: `a.b.C` in a string also covers `a.b.C$Inner`.
    var name = type
    while (true) {
        if (name in namedInStrings) return true
        val cut = name.lastIndexOf('$')
        if (cut < 0) return false
        name = name.substring(0, cut) + ";"
    }
}

fun relocateExtension(file: File) {
    val dex = file.inputStream().buffered().use { DexBackedDexFile.fromInputStream(Opcodes.forApi(29), it) }

    val namedInStrings = HashSet<String>()
    for (classDef in dex.classes) {
        for (method in classDef.methods) {
            for (instruction in method.implementation?.instructions ?: continue) {
                val string = ((instruction as? ReferenceInstruction)?.reference as? StringReference)?.string ?: continue
                if (string.length in 3..200 && !string.contains(' ')) {
                    namedInStrings += "L" + string.replace('.', '/').removePrefix("L").removeSuffix(";") + ";"
                }
            }
        }
    }

    val relocated = dex.classes.filterNot { keepsName(it, namedInStrings) }.map { it.type }.toHashSet()
    fun relocate(type: String): String {
        val dims = type.indexOfFirst { it != '[' }
        val base = type.substring(dims)
        return if (base in relocated) type.substring(0, dims) + base.removeSuffix(";") + relocationSuffix + ";" else type
    }

    val rewriter = DexRewriter(object : RewriterModule() {
        override fun getTypeRewriter(rewriters: Rewriters): Rewriter<String> = Rewriter { relocate(it) }
    })
    val rewritten = rewriter.dexFileRewriter.rewrite(dex)
    val pool = DexPool(dex.opcodes)
    rewritten.classes.forEach(pool::internClass)
    val output = File(file.parentFile, file.name + ".tmp")
    pool.writeTo(FileDataStore(output))
    if (!file.delete() || !output.renameTo(file)) error("Could not replace $file")
    logger.lifecycle("Gave ${relocated.size} of ${dex.classes.size} library classes in ${file.name} their own names")
}

tasks.named("syncExtension") {
    doLast {
        outputs.files.asFileTree.matching { include("**/*.mpe") }.forEach(::relocateExtension)
    }
}
