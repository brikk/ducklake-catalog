plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    // Declared here (apply false) so vanniktech's shared MavenCentralBuildService is loaded
    // once in the root classloader scope. Without this, applying the plugin to two sibling
    // modules (ducklake-catalog + ducklake-test-corpus-replay) loads the build service under
    // conflicting scopes and `prepareMavenCentralPublishing` fails to create. Only affects the
    // Central publish path (mavenLocal doesn't use the service), so it passed local smoke.
    alias(libs.plugins.vanniktech.publish) apply false
}

group = "dev.brikk.ducklake"
version = "0.21.0-SNAPSHOT"

// Prints the resolved project version (used by the release workflow's SNAPSHOT guard).
tasks.register("printVersion") {
    val v = version.toString()
    doLast { println(v) }
}

// Publication preflight reads configured project AND Maven publication versions, not source-text regexes.
tasks.register("writePublicationVersions") {
    val report = layout.buildDirectory.file("publication-versions.tsv")
    outputs.file(report)
    outputs.upToDateWhen { false }
    notCompatibleWithConfigurationCache("Reports the evaluated publication model for release preflight")
    doLast {
        val versions = linkedMapOf(":" to rootProject.version.toString())
        rootProject.subprojects.sortedBy { it.path }.forEach { module ->
            versions[module.path] = module.version.toString()
            module.extensions.findByType(org.gradle.api.publish.PublishingExtension::class.java)
                ?.publications?.withType(org.gradle.api.publish.maven.MavenPublication::class.java)
                ?.forEach { publication -> versions["${module.path}@${publication.name}"] = publication.version }
        }
        report.get().asFile.apply {
            parentFile.mkdirs()
            writeText(versions.entries.joinToString("\n", postfix = "\n") { "${it.key}\t${it.value}" })
        }
    }
}
