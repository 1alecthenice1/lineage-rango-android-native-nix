// Same toolchain as tools/updater-preview. Sources: the patched iconloaderlib (copied in by
// steps/icon-preview.sh into build/shared) + stubs for the two platform-internal classes it uses.
plugins {
    id("com.android.application") version "9.0.0"
}
val shared = layout.buildDirectory.dir("shared").get().asFile
android {
    namespace = "com.android.launcher3.icons"        // iconloaderlib's R
    compileSdk = 36
    buildToolsVersion = "36.1.0"
    defaultConfig {
        applicationId = "lineage.rango.iconpreview"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "preview"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    sourceSets["main"].kotlin.srcDir(shared.resolve("java"))
    sourceSets["main"].java.srcDir(shared.resolve("java"))
    sourceSets["main"].kotlin.srcDir(file("stubs"))
    sourceSets["main"].java.srcDir(file("stubs"))
    sourceSets["main"].res.srcDir(shared.resolve("res"))
}
dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.annotation:annotation:1.9.1")
}
