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
