plugins {
    id("java")
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.vlanse.glmr"
version = "0.1.8"

repositories {
    mavenCentral()
    intellijPlatform {
        localPlatformArtifacts()
    }
}

dependencies {
    intellijPlatform {
        local("/Applications/GoLand.app/Contents")
        bundledModule("intellij.platform.builtInServer.impl")
    }
}

intellijPlatform {
    buildSearchableOptions = false
    instrumentCode = false

    pluginConfiguration {
        name = "GLMR Bridge"
        ideaVersion {
            sinceBuild = "232"
            untilBuild = provider { null }
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.encoding = "UTF-8"
}
