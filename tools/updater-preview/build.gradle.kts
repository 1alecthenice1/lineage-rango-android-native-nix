// Versions follow packages/apps/Updater's gradle/libs.versions.toml (LineageOS 24).
plugins {
    id("com.android.application") version "9.0.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.0"
}

// copied in by steps/updater-preview.sh: the Updater's rango/ screen + the state classes it draws
val shared = layout.buildDirectory.dir("shared").get().asFile

android {
    namespace = "org.lineageos.updater"          // so the copied files' R references resolve
    compileSdk = 36
    buildToolsVersion = "36.1.0"
    defaultConfig {
        applicationId = "lineage.rango.updaterpreview"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "preview"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    sourceSets["main"].kotlin.srcDir(shared.resolve("java"))
    sourceSets["main"].res.srcDir(shared.resolve("res"))
}

dependencies {
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3:1.4.0-alpha16")
    implementation("androidx.compose.runtime:runtime:1.9.0-beta01")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.core:core-ktx:1.17.0")
}
