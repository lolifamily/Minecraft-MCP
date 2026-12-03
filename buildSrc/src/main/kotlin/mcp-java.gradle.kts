// Every project that compiles Java: :bridge directly, the rest through multiloader-common. The root does not.
plugins {
    id("mcp-base")
    `java-library`
    checkstyle
}

// Without this javac follows the build jvm's default charset, and our .java sources hold non-ASCII.
tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }

// Java linter — Checkstyle (google_checks base + Fabric Mixin rules; see checkstyle.xml). On the loaders src/**/*.java
// is empty (common's java is a compileJava input, not a srcDir), so it scans common exactly once, in :common — mirrors
// the kotlin story in multiloader-common.
checkstyle {
    // MUST pin: Gradle's default Checkstyle predates checkstyle.xml, which is from checkstyle master (SWITCH_RULE /
    // LITERAL_WHEN tokens, TextBlockGoogleStyleFormatting) — an older engine fails with "Unable to create Root Module".
    // 14.0.0 was the first matching release.
    toolVersion = "14.4.0"
    configFile = layout.settingsDirectory.file("checkstyle.xml").asFile
    // google_checks reports every violation at severity=warning and Gradle only fails on errors, so without this the
    // linter is advisory and nothing it finds ever blocks a build.
    maxWarnings = 0
}
