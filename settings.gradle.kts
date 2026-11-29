pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Onyx Boox SDK (pen / raw drawing / e-ink refresh control)
        maven { url = uri("https://repo.boox.com/repository/maven-public/") }
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "OnyxNotes"
include(":app")
include(":transcriber")
