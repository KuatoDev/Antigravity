// SDK location is resolved by Gradle itself from local.properties
// (sdk.dir) or the ANDROID_HOME / ANDROID_SDK_ROOT environment variables.
// This file intentionally never writes local.properties during
// configuration (UI-R6): auto-writing it broke configuration cache and
// could overwrite the user's own sdk.dir, and the old block contained a
// hardcoded personal Windows path. If the SDK is not
// found, Gradle reports it and the user sets sdk.dir once in
// local.properties.

val rootDirFile = rootDir

val agyDir = java.io.File("/data/user/0/com.agy/files")
if (agyDir.exists()) {
  val tmpDir = java.io.File(agyDir, "tmp").apply { mkdirs() }
  if (System.getProperty("java.io.tmpdir").isNullOrBlank() || System.getProperty("java.io.tmpdir") == "/tmp") {
    System.setProperty("java.io.tmpdir", tmpDir.absolutePath)
  }
  if (System.getProperty("user.home").isNullOrBlank() || System.getProperty("user.home") == "/") {
    System.setProperty("user.home", agyDir.absolutePath)
  }
  if (System.getProperty("ANDROID_USER_HOME").isNullOrBlank()) {
    System.setProperty("ANDROID_USER_HOME", java.io.File(agyDir, ".android").absolutePath)
  }
}

val localGradlePropsFile = listOf(
  java.io.File(rootDirFile, "gradle-local.properties"),
  java.io.File(rootDirFile, "gradle.local.properties")
).firstOrNull { it.exists() }

if (localGradlePropsFile != null) {
  java.util.Properties().apply {
    localGradlePropsFile.inputStream().use { load(it) }
    forEach { key, value ->
      val k = key.toString()
      val v = value.toString()
      if (k.startsWith("systemProp.")) {
        System.setProperty(k.removePrefix("systemProp."), v)
      }
    }
  }
}

pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
        includeGroupByRegex("androidx.*")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
  }
}

rootProject.name = "Antigravity"

include(":app")
