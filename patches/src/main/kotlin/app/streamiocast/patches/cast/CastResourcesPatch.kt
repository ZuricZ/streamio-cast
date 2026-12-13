package app.streamiocast.patches.cast

import app.morphe.patcher.resource.hasResourceId
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.readXml
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.resource.ResourceType

private const val NS_ANDROID = "android"

/** The app's Application class from the manifest, as a dex type, or null. Read by [castPatch]. */
internal var applicationClassType: String? = null

/**
 * Manifest entries and library resources for the Cast extension.
 */
internal val castResourcesPatch = patch {
    execute {
        resourceXml("AndroidManifest.xml").use { manifest ->
            val application = manifest.elements("application").first()
            val packageName = manifest.root.attribute("package").orEmpty()
            applicationClassType = application.attribute("$NS_ANDROID:name")?.let { name ->
                val full = if (name.startsWith(".")) packageName + name else if ('.' !in name) "$packageName.$name" else name
                "L" + full.replace('.', '/') + ";"
            }

            application.appendChild("activity") {
                setAttribute("$NS_ANDROID:name", EXTENSION_CAST_ACTIVITY_NAME)
                setAttribute("$NS_ANDROID:exported", "false")
                setAttribute("$NS_ANDROID:theme", "@android:style/Theme.DeviceDefault.DayNight")
                setAttribute("$NS_ANDROID:label", "Cast")
                setAttribute("$NS_ANDROID:configChanges", "orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden")
            }

            // Read by CastContext to create the CastOptions.
            application.appendChild("meta-data") {
                setAttribute("$NS_ANDROID:name", "com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME")
                setAttribute("$NS_ANDROID:value", EXTENSION_CAST_OPTIONS_PROVIDER_NAME)
            }

            // From the manifest of play-services-basement. Play services checks it before it loads the
            // Cast module; the value is in library-values.xml.
            val metaData = application.children.filter { it.tag == "meta-data" }.mapNotNull { it.attribute("$NS_ANDROID:name") }
            if ("com.google.android.gms.version" !in metaData) {
                application.appendChild("meta-data") {
                    setAttribute("$NS_ANDROID:name", "com.google.android.gms.version")
                    setAttribute("$NS_ANDROID:value", "@integer/google_play_services_version")
                }
            }

            // From the manifest of play-services-cast-framework, which Morphe does not merge.
            val permissions = manifest.elements("uses-permission").mapNotNull { it.attribute("$NS_ANDROID:name") }.toSet()
            if ("android.permission.ACCESS_NETWORK_STATE" !in permissions) {
                manifest.root.insertChild(application.index, "uses-permission") {
                    setAttribute("$NS_ANDROID:name", "android.permission.ACCESS_NETWORK_STATE")
                }
            }
            val queries = manifest.elements("queries").firstOrNull()
                ?: manifest.root.insertChild(application.index, "queries")
            queries.appendChild("package") {
                setAttribute("$NS_ANDROID:name", "com.google.android.gms.policy_cast_dynamite")
            }
        }

        // META-INF/services files of the bundled libraries, with the extension's class names (written
        // by the extension build). Morphe merges only dex code; ServiceLoader reads these from the APK.
        object {}.javaClass.getResourceAsStream("/extensions/extension.services")?.bufferedReader()?.use { reader ->
            reader.readLines().filter { '=' in it }.forEach { line ->
                val service = line.substringBefore('=')
                val file = resourceFile("META-INF/services/$service", false)
                file.parentFile.mkdirs()
                file.writeText(line.substringAfter('=').split(',').joinToString("\n", postfix = "\n"))
            }
        }

        // Value resources of the bundled libraries that the app does not have yet.
        // LibraryResources in the extension maps the libraries' R fields to them at runtime.
        val source = object {}.javaClass.getResourceAsStream("/stremio/cast/library-values.xml")
            ?: error("library-values.xml is missing from the patches file")
        readXml(source).use { values ->
            // The encoder reads the type of a values file from its name, so each type gets its own
            // file, such as res/values/bools.xml. Opened with copy = false, a file adds to the app's
            // resources of that type without reading them.
            values.root.children
                .groupBy { if (it.tag == "item") it.attribute("type") else it.tag }
                .forEach { (typeName, elements) ->
                    val type = typeName?.let(ResourceType::fromValueOrNull) ?: return@forEach
                    val missing = elements.filter { element ->
                        element.attribute("name")?.let { !hasResourceId(type, it) } ?: false
                    }
                    if (missing.isEmpty()) return@forEach
                    resourceXml("res/values/${typeName}s.xml", copy = false).use { target ->
                        missing.forEach { element ->
                            target.root.appendChild(element.tag) {
                                element.attributeNames.forEach { setAttribute(it, element.attribute(it)!!) }
                                text = element.text
                            }
                        }
                    }
                }
        }
    }
}
