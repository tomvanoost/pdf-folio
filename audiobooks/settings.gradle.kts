pluginManagement {
    repositories { maven("https://maven.google.com"); maven("https://maven-central.storage-download.googleapis.com/maven2"); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { maven("https://maven.google.com"); maven("https://maven-central.storage-download.googleapis.com/maven2"); mavenCentral() }
}
rootProject.name = "AudioBooks"
include(":app")
