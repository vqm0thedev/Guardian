plugins {
    java
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
}

group = "dev.guardian"
version = (findProperty("releaseVersion") as String?) ?: "1.1.1-dev"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    paperweight.paperDevBundle("1.21.11-R0.1-SNAPSHOT")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(21)
}

// Paper 1.20.5+ runs Mojang-mapped: ship the plugin unobfuscated, no reobf needed
paperweight.reobfArtifactConfiguration = io.papermc.paperweight.userdev.ReobfArtifactConfiguration.MOJANG_PRODUCTION

val bootstrapClasses = setOf("GuardianPlugin", "GuardianModule", "GuardianModules", "GuardianUpdater", "GitHubReleases")

fun isBootstrapClass(path: String): Boolean {
    val packagePath = "dev/guardian/raycastor/paper/"
    if (!path.startsWith(packagePath) || !path.endsWith(".class")) return false
    return path.removePrefix(packagePath).removeSuffix(".class").substringBefore('$') in bootstrapClasses
}

val coreJar by tasks.registering(Jar::class) {
    dependsOn(tasks.classes)
    archiveFileName = "guardian-core.jar"
    destinationDirectory = layout.buildDirectory.dir("core")
    from(sourceSets.main.get().output.classesDirs) {
        exclude { isBootstrapClass(it.path) }
    }
    manifest.attributes("Guardian-Core-API" to "1", "Implementation-Version" to project.version)
}

tasks {
    compileJava {
        options.encoding = "UTF-8"
        options.release = 21
    }
    processResources {
        inputs.property("version", project.version)
        filesMatching("plugin.yml") { expand("version" to project.version) }
    }
    jar {
        archiveBaseName = "GuardianRaycastor-Paper"
        exclude { it.path.endsWith(".class") && !isBootstrapClass(it.path) }
        from(coreJar) { into("META-INF") }
    }
}
