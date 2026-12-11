// Preview of our Updater screen (patches/packages/apps/Updater, rango/ package) on the phone
// with fake states — no platform key, no update_engine. Built by steps/updater-preview.sh.
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { google(); mavenCentral() }
}
rootProject.name = "updater-preview"
