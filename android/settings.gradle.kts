pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // repo.boox.com only serves plain HTTP (its TLS handshake fails), so every artifact is checked
        // against the sha256 recorded in gradle/verification-metadata.xml
        maven {
            url = uri("http://repo.boox.com/repository/maven-public/")
            isAllowInsecureProtocol = true
            content { includeGroup("com.onyx.android.sdk") }
        }
        // jcenter mirror for two stale transitive deps of onyxsdk-base
        maven {
            url = uri("http://repo.boox.com/repository/proxy-public/")
            isAllowInsecureProtocol = true
            content { includeModule("pub.devrel", "easypermissions"); includeModule("com.tencent", "mmkv") }
        }
    }
}
rootProject.name = "reader"
include(":app")
