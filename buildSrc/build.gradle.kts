plugins {
    // `kotlin-dsl` compiles the src/main/kotlin helpers (mcp.McpVersions / McpRun / PropertiesFileValueSource) AND
    // the precompiled *.gradle.kts convention plugins together, in one source set — so the convention scripts see the
    // helper classes with no extra classpath wiring.
    `kotlin-dsl`
    // Versioned: the dependencies below feed the main build's buildscript, not buildSrc's own. Keep both in sync.
    // The linters are the conventions', applied here by hand: a build can't apply the plugins it is compiling.
    id("org.jetbrains.dokka") version "2.3.0"
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
    id("dev.detekt") version "2.0.0-alpha.6"
}

// The Kotlin Gradle plugin is a buildSrc DEPENDENCY, not applied: multiloader-common references JvmTarget /
// KotlinCompile directly, and buildSrc's classpath is the one classloader every subproject shares — so every project
// applying it gets a SINGLE plugin load, no "plugin loaded multiple times in different subprojects" warning.
// multiloader-common applies it with no version. (`kotlin-dsl` applies Gradle's embedded Kotlin only to compile
// buildSrc; the mod's own kotlin is the one declared below.)
repositories {
    gradlePluginPortal()
    mavenCentral()
}

// HTML only — buildSrc publishes nothing, so no javadocJar (DGPv2 enables just HTML by default).
// ./gradlew -p buildSrc dokkaGeneratePublicationHtml -> buildSrc/build/dokka/html
dokka {
    dokkaSourceSets.named("main") {
        // `kotlin-dsl` puts its generated adapters in this same source set and suppressGeneratedFiles misses
        // build/generated-sources — without this the docs carry a [root] package of *Plugin glue.
        sourceRoots.setFrom(file("src/main/kotlin"))
    }
}

// kotlin-dsl registers its generated sources as plain main.kotlin directories, not KGP's generatedKotlin, so the
// linters take them for ours. Each is a source root of its own and patterns only match below the root, hence a
// predicate on the file.
val kotlinDslGenerated = Spec<FileTreeElement> { "/build/generated-sources/kotlin-dsl-" in it.file.invariantSeparatorsPath }

// The conventions' linter settings, which this build can't apply to itself; keep them in sync.
ktlint {
    version.set("1.8.0")
    filter { exclude(kotlinDslGenerated) }
}
detekt {
    buildUponDefaultConfig = true
    config.setFrom(file("../config/detekt/detekt.yml"))
}
// The precompiled scripts are build scripts: ktlint's alone, as in the main build. detekt has no Gradle script
// definition and resolves nothing in them (detekt/detekt#5501).
tasks.withType<dev.detekt.gradle.Detekt>().configureEach {
    exclude(kotlinDslGenerated)
    exclude("**/*.gradle.kts")
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    // Dokka — same buildSrc-classpath route as the Kotlin plugin above, so multiloader-common can apply it directly.
    implementation("org.jetbrains.dokka:dokka-gradle-plugin:2.3.0")
    // Same route, so the convention scripts can apply these and reference their types directly. The rule for all
    // three: on this classpath AND out of settings.gradle.kts's pluginManagement — listed in both, a plugin loads
    // twice and the second scope dies with "No service of type ClassLoaderScope". None of them drags a
    // kotlin-gradle-plugin of its own.
    implementation("io.github.ben-manes:gradle-versions-plugin:0.67.0")
    implementation("org.jlleitschuh.gradle:ktlint-gradle:14.2.0")
    // 2.0.0-alpha line (new plugin id 'dev.detekt'): the stable 1.x line rejects our JDK-25 build's --jvm-target 25.
    implementation("dev.detekt:detekt-gradle-plugin:2.0.0-alpha.6")
    // Parent-first: this classpath's copy is the one :paper's run-paper gets, so hold it at what run-task needs.
    runtimeOnly(platform("org.jetbrains.kotlinx:kotlinx-serialization-bom:1.11.0"))
}
