package app.streamiocast.patches.cast

import app.morphe.patcher.resource.hasResourceId
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.readXml
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.resource.ResourceType

private const val NS_ANDROID = "android"

/**
 * Manifest entries and library resources for the Cast extension.
 */
internal val castResourcesPatch = patch {
    execute {
        resourceXml("AndroidManifest.xml").use { manifest ->
            val application = manifest.elements("application").first()

            application.appendChild("activity") {
                setAttribute("$NS_ANDROID:name", EXTENSION_CAST_ACTIVITY_NAME)
                setAttribute("$NS_ANDROID:exported", "false")
                setAttribute("$NS_ANDROID:theme", "@android:style/Theme.DeviceDefault.DayNight")
                setAttribute("$NS_ANDROID:label", "Cast")
                setAttribute("$NS_ANDROID:configChanges", "orientation|screenSize|screenLayout|keyboardHidden|uiMode")
            }

            // Read by CastContext to create the CastOptions.
            application.appendChild("meta-data") {
                setAttribute("$NS_ANDROID:name", "com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME")
                setAttribute("$NS_ANDROID:value", EXTENSION_CAST_OPTIONS_PROVIDER_NAME)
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

        // Value resources of the bundled libraries that the app does not have yet.
        // LibraryResources in the extension maps the libraries' R fields to them at runtime.
        val source = object {}.javaClass.getResourceAsStream("/stremio/cast/library-values.xml")
            ?: error("library-values.xml is missing from the patches file")
        readXml(source).use { values ->
            resourceXml("res/values/streamiocast_cast.xml", copy = false).use { target ->
                values.root.children.forEach { element ->
                    val typeName = if (element.tag == "item") element.attribute("type") else element.tag
                    val type = typeName?.let(ResourceType::fromValueOrNull) ?: return@forEach
                    val name = element.attribute("name") ?: return@forEach
                    if (!hasResourceId(type, name)) target.root.appendCopy(element)
                }
            }
        }
    }
}
