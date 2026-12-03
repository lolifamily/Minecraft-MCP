import com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask

// What the root's allprojects{} used to do. Isolated Projects forbids a project configuring its children, so each
// project applies this itself: the root directly, everything else through mcp-java.
plugins {
    id("io.github.ben-manes.versions")
    // On every project, Kotlin or not: each has a build script, the root settings.gradle.kts as well, and ktlint lints
    // the *.kts in the project directory with or without a Kotlin plugin. Kotlin projects add their source sets.
    id("org.jlleitschuh.gradle.ktlint")
}

// Dependency-update reporter. Usage: ./gradlew dependencyUpdates — no flags. Under the configuration cache it resolves
// while the entry is stored, which is why gradle.properties stores in parallel.
tasks.named<DependencyUpdatesTask>("dependencyUpdates").configure {
    // Built-in since 0.64.0, marker-based (alpha/beta/rc/snapshot...): drops a pre-release candidate only while the
    // CURRENT version is a release, so a -SNAPSHOT pin like loom's still surfaces its updates; also defaults
    // gradleReleaseChannel to "current". NOT a rejectVersionIf calling a helper declared in this script: that lambda
    // captures the script object, and 0.64.0 then withholds the root report from the configuration cache.
    rejectPreReleases = true
}

// The ktlint ENGINE version moves independently of the plugin's, and the plugin's default engine lags behind.
// Pin it, or `dependencyUpdates` reports an upgrade no version bump can take.
ktlint {
    version.set("1.8.0")
}
