import org.jetbrains.intellij.platform.gradle.extensions.intellijPlatform

pluginManagement {
  repositories {
    gradlePluginPortal()
    mavenCentral()
  }
}

plugins {
  id("org.jetbrains.intellij.platform.settings") version "2.18.1"
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
  }
}

rootProject.name = "english-syntax-extension"
include(":intellij-plugin")

// 本地客户端打包只归档插件源码，不包含独立的后端工程。
if (file("syntax-api/settings.gradle").isFile) {
  includeBuild("syntax-api")
}
