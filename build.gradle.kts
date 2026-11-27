plugins {
    java
    // johnrengelman's shadow is abandoned and fails on Gradle 9; this fork is the live one.
    id("com.gradleup.shadow") version "9.6.1"
}

group = "com.hyzensmp"
version = "0.1.0"

// Bytecode targets Java 25, matching the live stack (all plugins are class version 69) and the
// JDK 25 the box runs. Paper 26.1.2's module metadata also expects a modern JVM, so leave this
// alone unless the whole stack moves together.
java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://jitpack.io")
    maven("https://repo.xenondevs.xyz/releases") // InvUI
    maven("https://maven.enginehub.org/repo/") // WorldGuard/WorldEdit
    maven("https://repo.grim.ac/snapshots") // GrimAPI
    maven("https://repo.extendedclip.com/releases/") // PlaceholderAPI
}

dependencies {
    // Provided by the server at runtime. Brings Adventure (MiniMessage, action bar) transitively.
    // paper-api, not folia-api: we run Paper 26.1.2. Our code still only uses the region schedulers
    // (Paper implements them, mapped to the main thread), so it stays runnable on Folia unchanged.
    compileOnly("io.papermc.paper:paper-api:26.1.2.build.74-stable")
    // LuckPerms API for chat prefixes/suffixes. Runtime-provided by the LuckPerms plugin.
    compileOnly("net.luckperms:api:5.4")
    // Legacy Vault economy API (Economy, AbstractEconomy). Runtime-provided by VaultUnlocked.
    // Exclude its ancient transitive org.bukkit:bukkit, which clashes with paper-api's bukkit capability.
    compileOnly("com.github.MilkBowl:VaultAPI:1.7") {
        exclude(group = "org.bukkit", module = "bukkit")
    }

    // Matches the pinned worldguard-bukkit-7.0.17.jar. Soft dependency: the combat module's safe-zone
    // check is skipped when WorldGuard is absent, so never promote this past compileOnly. WorldEdit
    // comes in transitively for BukkitAdapter and is supplied at runtime by FAWE (provides: WorldEdit).
    compileOnly("com.sk89q.worldguard:worldguard-bukkit:7.0.17")

    // The API grimac-bukkit-2.3.74 was built against (its libs.versions.toml pins grim-api 1.6.0.9).
    // Soft dependency, like WorldGuard: only module.anticheat.GrimFlags imports it, so never shade it.
    compileOnly("ac.grim.grimac:GrimAPI:1.6.0.9")

    // Matches the pinned PlaceholderAPI-2.12.3.jar. Soft dependency: only LeaderboardExpansion imports it.
    compileOnly("me.clip:placeholderapi:2.12.3") {
        isTransitive = false
    }

    // Fetched at runtime by Paper's library loader; keep these versions in step with plugin.yml.
    compileOnly("org.postgresql:postgresql:42.7.13")
    compileOnly("com.zaxxer:HikariCP:7.1.0")

    // Pinned to the MC version: 26.1.2 needs 2.0.0-2.1.x, 26.2 needs 2.2.0+.
    implementation("xyz.xenondevs.invui:invui:2.1.1") {
        exclude(group = "org.jetbrains", module = "annotations")
        exclude(group = "org.jspecify", module = "jspecify")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(25)
}

// Same source, same bytes: a local build of a release tag reproduces the checksum hyzen-server pins.
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.jar {
    archiveClassifier.set("unshaded")
}

tasks.shadowJar {
    archiveClassifier.set("")
    archiveFileName.set("HyzenCore.jar")
    relocate("xyz.xenondevs.invui", "com.hyzensmp.core.lib.invui")
}

// doNotTrackState: the destination is a live runtime dir (locked DBs, world files); Gradle must
// not hash it for up-to-date checks, or a running server breaks the build.
val serverPlugins = file(
    (findProperty("hyzen.serverDir") as String?)
        ?: System.getenv("HYZEN_SERVER_DIR")
        ?: "${rootDir}/../../hyzen-server/server"
).resolve("plugins")

tasks.register<Copy>("deployPlugin") {
    doNotTrackState("copies into the live server runtime directory")
    onlyIf { serverPlugins.isDirectory }
    dependsOn(tasks.shadowJar)
    from(tasks.shadowJar.flatMap { it.archiveFile })
    into(serverPlugins)
}

tasks.build {
    finalizedBy("deployPlugin")
}
