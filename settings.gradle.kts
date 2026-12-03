pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        maven { url = uri("https://maven.wagyourtail.xyz/releases") } // Unimined (common's MC provider)
        // Unimined's lts/1.4 snapshots, for the forceReload read that no longer breaks Isolated Projects. Only the
        // newest snapshot build is retained there, so a timestamped pin would 404 on the next push: this floats.
        maven {
            url = uri("https://maven.wagyourtail.xyz/snapshots")
            mavenContent {
                includeGroup("xyz.wagyourtail.unimined")
                snapshotsOnly()
            }
        }
        maven { name = "Fabric"; url = uri("https://maven.fabricmc.net") }               // net.fabricmc.*, fabric-loom
        maven { name = "Sponge"; url = uri("https://repo.spongepowered.org/repository/maven-public") } // org.spongepowered.*
        maven { name = "Forge"; url = uri("https://maven.minecraftforge.net") }         // net.minecraftforge.*
    }
    // Plugin versions resolve build-wide from here; the projects that apply them do so with no version. Every other
    // plugin is deliberately absent — it rides the buildSrc classpath, the node's `mc` catalog, or an inline version in
    // the project that applies it; see those files. A plugin listed BOTH here and on the buildSrc classpath loads
    // twice, and the second scope dies with "No service of type ClassLoaderScope".
    plugins {
        id("net.neoforged.moddev") version "2.0.148"
        id("xyz.wagyourtail.unimined") version "1.4.2-SNAPSHOT"
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "Minecraft-MCP"
// Everything except :neoforge builds for every MC version we target, so it's always included.
include("common")
include("fabric")
include("forge")
include("bridge")
include("paper")

// NeoForge only exists from 1.20.1, so include :neoforge ONLY when the active node ships NeoForge coordinates — a
// node without it never configures the project and can't fail on missing coords. Resolution order mirrors
// McpVersions.
val active: String = (
    startParameter.projectProperties["mcVersion"]
        ?: System.getenv("MCP_MC_VERSION")
        ?: file("versions/current").let { if (it.exists()) it.readText() else "1.20.6" }
    ).trim()

// The `mc` catalog isn't queryable here (it's realized during project resolution, not settings evaluation), so
// gate on neoforge_loader_version_range — a NeoForge-only key that stays in the node's gradle.properties.
val nodeProps = java.util.Properties()
val nodeFile = file("versions/$active/gradle.properties")
if (nodeFile.exists()) nodeFile.inputStream().use { nodeProps.load(it) }
if (nodeProps.getProperty("neoforge_loader_version_range") != null) include("neoforge")

// Expose the active node's version NUMBERS as the `mc` version catalog, selected by the same active-version
// resolution used above. from() may be called only once per catalog — `active` is a single path, so fine.
dependencyResolutionManagement {
    versionCatalogs {
        create("mc") {
            from(files("versions/$active/libs.versions.toml"))
        }
    }
}
