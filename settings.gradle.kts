rootProject.name = "kotlin-debug-adapter"

include("adapter")

pluginManagement {
    repositories {
        gradlePluginPortal()
    }

    plugins {
        val kotlinVersion: String by settings
        kotlin("jvm") version "$kotlinVersion" apply false
        id("com.jaredsburrows.license") version "0.8.42" apply false
    }
}
