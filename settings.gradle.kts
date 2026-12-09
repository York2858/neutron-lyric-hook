@file:Suppress("UnstableApiUsage")

import java.util.Properties

val localPropsFile = File(rootDir, "local.properties")
val localProps = Properties().apply {
    if (localPropsFile.isFile) {
        localPropsFile.inputStream().use { load(it) }
    }
}
val localMavenCacheDir = localProps.getProperty("mavenCacheDir")
    ?: System.getenv("MAVEN_CACHE_DIR")

pluginManagement {
    repositories {
        val propsFile = File(settingsDir, "local.properties")
        val cacheDir = if (propsFile.isFile) {
            java.util.Properties().apply { propsFile.inputStream().use { load(it) } }.getProperty("mavenCacheDir")
        } else {
            null
        } ?: System.getenv("MAVEN_CACHE_DIR")
        if (!cacheDir.isNullOrBlank() && File(cacheDir).isDirectory) {
            maven {
                url = uri(File(cacheDir).toURI())
                metadataSources { gradleMetadata(); mavenPom(); artifact() }
            }
        }
        mavenLocal()
        mavenCentral()
        google()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (!localMavenCacheDir.isNullOrBlank() && File(localMavenCacheDir).isDirectory) {
            maven {
                url = uri(File(localMavenCacheDir).toURI())
                metadataSources { gradleMetadata(); mavenPom(); artifact() }
                // Some local caches only contain the provider POM. Resolve its AAR from Central.
                content { excludeGroup("io.github.proify.lyricon") }
            }
        }
        mavenLocal()
        mavenCentral()
        google()
    }
}

rootProject.name = "NeutronLyricHook"
include(":app")
