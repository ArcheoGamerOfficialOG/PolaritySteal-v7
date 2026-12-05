plugins {
    java
}

group = "dev.arcsmp"
version = "1.1.0"

// To target a newer Paper API (e.g. 26.3), change this one value.
val paperVersion = "26.1.2.build.+"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperVersion")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25)) // Paper 26.x requires Java 25
}

tasks.processResources {
    filesMatching("plugin.yml") { expand("version" to project.version) }
}
