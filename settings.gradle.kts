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
        // LiveKit Android SDK uses some dependencies hosted on JitPack.
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "NexusLiveKitCameraTest"
include(":app")
