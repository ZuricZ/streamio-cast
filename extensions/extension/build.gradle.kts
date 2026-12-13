extension {
    name = "extensions/extension.mpe"
}

android {
    namespace = "app.streamiocast.extension"
}

dependencies {
    // Bundled into the extension dex. Their Android resources are not merged by Morphe:
    // the castResourcesPatch adds the value resources and LibraryResources remaps the ids at runtime.
    implementation("com.google.android.gms:play-services-cast-framework:22.1.0")
    implementation("androidx.mediarouter:mediarouter:1.8.1")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
