plugins {
    id("multiloader-loader")
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

val mcVersion: String = mc.versions.minecraft.get()

// Run JVM args: shared values via mcp.McpRun.jvmArgs; only the class dirs differ. paper's Kotlin classes land in
// build/classes/kotlin/main. No dev classes: run-paper loads this plugin from its built jar, which the overlay already
// widens. multiloader-loader already names `runServer` in runTaskNames, so copyMcpKotlin, :bridge:jar and the
// JVM-version pin come for free.
val mcpArgs = mcp.McpRun.jvmArgs(project, layout.buildDirectory.dir("classes/kotlin/main").get().asFile.absolutePath, null)

// Minecraft is here only to COMPILE common's injected source, a third of which references net.minecraft. It comes from
// :common, the one Unimined setup in the build (why only one: see vanillaMinecraft there), and is appended to the
// source set's classpath exactly where Unimined itself appended it: after the regular compile classpath and outside its
// conflict resolution, so javac, kotlinc and Dokka see the same jars in the same order.
val vanillaMinecraft = configurations.create("vanillaMinecraft") {
    isCanBeConsumed = false
    isCanBeResolved = true
}
sourceSets.main {
    compileClasspath += vanillaMinecraft
}

repositories {
    maven {
        name = "PaperMC"
        url = uri("https://repo.papermc.io/repository/maven-public/")
    }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:${mc.versions.paperApi.get()}")
    "vanillaMinecraft"(project(path = ":common", configuration = "vanillaMinecraft"))
}

// No runtime/packaging block for the Kotlin + ByteBuddy the other loaders route through additionalRuntimeClasspath
// and jarJar/include: plugin.yml's `libraries:` covers both, so the dev run exercises the production mechanism.
tasks.runServer {
    minecraftVersion(mcVersion)
    jvmArgs(mcpArgs)
}

// Nothing on a Bukkit host reads a mixin, so common's three are not compiled at all — that, not an exclude on the
// jar, is what keeps org.spongepowered:mixin off this module's classpath. Their config file goes with them.
tasks.named<JavaCompile>("compileJava") {
    exclude("**/minecraftmcp/mixin/**")
}
tasks.named<ProcessResources>("processResources") {
    exclude("*.mixins.json")
}
