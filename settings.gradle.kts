pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { google(); mavenCentral() }
}
rootProject.name = "ahoy"
include(":app", ":library", ":player", ":import-streaming", ":import-free", ":downloader")
