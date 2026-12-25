pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven("https://jitpack.io")
    }
}

rootProject.name = "CloudstreamPlugins"

// Bu liste içerisine yazılan klasörler derlemeye dahil edilmez
val disabled = listOf(
    "__Temel",
    "CineStream",
    "XStreamIPTVApp", // Standalone Android app; not a CloudStream plugin.
)

File(rootDir, ".").eachDir { dir ->
    if (!disabled.contains(dir.name) && File(dir, "build.gradle.kts").exists()) {
        include(dir.name)
    }
}

fun File.eachDir(block: (File) -> Unit) {
    listFiles()?.filter { it.isDirectory }?.forEach { block(it) }
}
