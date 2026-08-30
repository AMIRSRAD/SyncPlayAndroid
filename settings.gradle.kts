// Google's servers (dl.google.com / maven.google.com) are not reachable from this
// network, so every Google-hosted artifact is pulled from mirrors that are.
// mavenCentral() is reachable directly and stays as the source of truth for the rest.
pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        mavenCentral()
    }
}

rootProject.name = "SyncPlayAndroid"

include(":core")
include(":app")
