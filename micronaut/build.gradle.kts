import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import java.security.MessageDigest

plugins {
    java
    id("io.micronaut.application") version "5.1.0"
    id("io.micronaut.aot") version "5.1.0"
    id("com.gradleup.shadow") version "9.6.1"
}

group = "ai.intellistream"
version = "2.0.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

val micronautPlatformVersion = "5.2.11"
val commonmarkVersion = "0.33.0"
val luceneVersion = "10.6.1"
val testcontainersVersion = "2.0.5"

micronaut {
    version(micronautPlatformVersion)
    runtime("netty")
    testRuntime("junit5")
    processing {
        incremental(true)
        annotations("ai.intellistream.chat.*")
    }
    aot {
        optimizeServiceLoading = true
        convertYamlToJava = true
        precomputeOperations = true
        cacheEnvironment = true
        optimizeClassLoading = true
        deduceEnvironment = true
        optimizeNetty = true
    }
}

// Reuse root Flyway SQL migrations, static files, built Closure Compiler bundles, and Thymeleaf
// templates so there is a single source of truth, while re-bundling chat.bundle.min.js and
// conversation.bundle.min.js with Micronaut's native JSON-over-WebSocket shared-stomp.js.
val closureCompiler = configurations.create("closureCompiler")

val rootStaticDir = rootProject.file("src/main/resources/static")
val mnStaticDir = file("src/main/resources/static")
val mnGeneratedAssetsDir = layout.buildDirectory.dir("generated/micronaut-assets")

fun resolveMicronautManifestSources(manifestRelativePath: String): List<File> {
    val manifest = File(rootStaticDir, manifestRelativePath)
    val dir = manifest.parentFile
    val requirePattern = Regex("""^\s*//=\s*require\s+(.+?)\s*$""")
    val out = mutableListOf<File>()
    manifest.forEachLine { line ->
        val m = requirePattern.matchEntire(line) ?: return@forEachLine
        val rel = m.groupValues[1].trim()
        val mnOverride = File(mnStaticDir, "js/$rel")
        val resolved = if (mnOverride.exists()) mnOverride else File(dir, rel)
        require(resolved.exists()) { "Manifest '$manifestRelativePath' requires missing file: $resolved" }
        if (resolved !in out) out.add(resolved)
    }
    return out
}

fun registerMicronautJsBundle(taskName: String, manifestRel: String, outputRel: String) =
    tasks.register<JavaExec>(taskName) {
        group = "build"
        description = "Bundle Micronaut JS asset '$outputRel' with native JSON-over-WebSocket transport"
        val manifestFile = File(rootStaticDir, manifestRel)
        val sources = resolveMicronautManifestSources(manifestRel)
        val outFile = mnGeneratedAssetsDir.get().file("static/$outputRel").asFile
        inputs.file(manifestFile)
        inputs.files(sources)
        outputs.file(outFile)
        doFirst { outFile.parentFile.mkdirs() }
        classpath = closureCompiler
        mainClass.set("com.google.javascript.jscomp.CommandLineRunner")
        val cliArgs = mutableListOf(
            "--compilation_level", "SIMPLE",
            "--language_in", "ECMASCRIPT_NEXT",
            "--language_out", "ECMASCRIPT_2021",
            "--warning_level", "QUIET",
            "--js_output_file", outFile.absolutePath
        )
        sources.forEach { cliArgs.addAll(listOf("--js", it.absolutePath)) }
        args = cliArgs
    }

val mnChatBundle = registerMicronautJsBundle("micronautChatBundle", "js/chat.manifest.js", "js/chat.bundle.min.js")
val mnConvBundle = registerMicronautJsBundle("micronautConversationBundle", "js/conversation.manifest.js", "js/conversation.bundle.min.js")

val generateMicronautAssetRegistry = tasks.register("generateMicronautAssetRegistry") {
    group = "build"
    description = "Update asset-bundles.properties hashes for Micronaut's native-WS chat/conversation bundles"
    dependsOn(":buildAssets", mnChatBundle, mnConvBundle)
    val rootRegistry = rootProject.layout.buildDirectory.file("generated/assets/asset-bundles.properties")
    val chatFile = mnGeneratedAssetsDir.map { it.file("static/js/chat.bundle.min.js") }
    val convFile = mnGeneratedAssetsDir.map { it.file("static/js/conversation.bundle.min.js") }
    val outRegistry = mnGeneratedAssetsDir.map { it.file("asset-bundles.properties") }
    inputs.file(rootRegistry)
    inputs.file(chatFile)
    inputs.file(convFile)
    outputs.file(outRegistry)
    doLast {
        fun sha10(f: File): String =
            MessageDigest.getInstance("SHA-256")
                .digest(f.readBytes())
                .joinToString("") { b -> "%02x".format(b) }
                .take(10)
        val chatHash = sha10(chatFile.get().asFile)
        val convHash = sha10(convFile.get().asFile)
        val lines = rootRegistry.get().asFile.readLines().map { line ->
            when {
                line.startsWith("chat.bundle=") -> "chat.bundle=/js/chat.bundle.min.js?v=$chatHash"
                line.startsWith("conversation.bundle=") -> "conversation.bundle=/js/conversation.bundle.min.js?v=$convHash"
                else -> line
            }
        }
        val dest = outRegistry.get().asFile
        dest.parentFile.mkdirs()
        dest.writeText(lines.joinToString("\n") + "\n")
    }
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(":buildAssets", generateMicronautAssetRegistry)
    // Micronaut's own generated bundles + patched registry come BEFORE root's generated assets so
    // DuplicatesStrategy.EXCLUDE keeps Micronaut's native JSON-over-WebSocket bundles and hashes.
    from(mnGeneratedAssetsDir)
    from("../src/main/resources/db/migration") {
        into("db/migration")
    }
    from("../src/main/resources/static") {
        into("static")
    }
    from(rootProject.layout.buildDirectory.dir("generated/assets"))
    from("../src/main/resources/templates") {
        into("views")
    }
    from("../src/main/resources/openapi") {
        into("openapi")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

dependencies {
    closureCompiler("com.google.javascript:closure-compiler:v20261216")
    // Compile-time annotation processors (zero runtime reflection)
    annotationProcessor(platform("io.micronaut.platform:micronaut-platform:$micronautPlatformVersion"))
    annotationProcessor("io.micronaut:micronaut-http-validation")
    annotationProcessor("io.micronaut.data:micronaut-data-processor")
    annotationProcessor("io.micronaut.serde:micronaut-serde-processor")
    annotationProcessor("io.micronaut.security:micronaut-security-annotations")
    annotationProcessor("io.micronaut.validation:micronaut-validation-processor")

    implementation(platform("io.micronaut.platform:micronaut-platform:$micronautPlatformVersion"))

    // Core HTTP + Netty + WebSocket + AOT
    implementation("io.micronaut:micronaut-http-server-netty")
    implementation("io.micronaut:micronaut-http-client")
    implementation("io.micronaut:micronaut-websocket")
    compileOnly("io.projectreactor:reactor-core")
    implementation("io.micronaut:micronaut-management")
    implementation("io.micronaut.serde:micronaut-serde-jackson")
    implementation("io.micronaut.validation:micronaut-validation")

    // Persistence: Micronaut Data JDBC (no Hibernate ORM) + HikariCP + Flyway + Postgres
    implementation("io.micronaut.data:micronaut-data-jdbc")
    implementation("io.micronaut.sql:micronaut-jdbc-hikari")
    implementation("io.micronaut.flyway:micronaut-flyway")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    // Explicit security pin above Micronaut 5.2.11 BOM (42.7.13) for CVE-2026-107314, CVE-2026-107315,
    // and CVE-2026-134841 through CVE-2026-134848 (removable once micronaut-platform BOM reaches 42.7.15+).
    runtimeOnly("org.postgresql:postgresql:42.7.15")

    // Security: OAuth2/OIDC + Bearer JWT + Session
    implementation("io.micronaut.security:micronaut-security-oauth2")
    implementation("io.micronaut.security:micronaut-security-jwt")
    implementation("io.micronaut.security:micronaut-security-session")
    // Explicit security pin above Micronaut 5.2.11 BOM (10.9.1) for JWE zip-bomb limit & DeflateUtils
    // resource leak fix (removable once micronaut-platform BOM reaches 10.11.1+).
    implementation("com.nimbusds:nimbus-jose-jwt:10.11.1")

    // Views (Thymeleaf 3.1) + Email + Metrics
    implementation("io.micronaut.views:micronaut-views-thymeleaf")
    implementation("io.micronaut.email:micronaut-email-javamail")
    implementation("io.micronaut.micrometer:micronaut-micrometer-core")

    // Domain libraries (unchanged from Spring Boot app)
    implementation("org.commonmark:commonmark:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-gfm-tables:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-autolink:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:$commonmarkVersion")
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("org.apache.lucene:lucene-core:$luceneVersion")
    implementation("org.apache.lucene:lucene-analysis-common:$luceneVersion")
    implementation("org.apache.lucene:lucene-queryparser:$luceneVersion")
    implementation("org.apache.lucene:lucene-highlighter:$luceneVersion")
    implementation("org.apache.tika:tika-core:4.3.0")

    // Logging + YAML config
    runtimeOnly("ch.qos.logback:logback-classic")
    runtimeOnly("org.yaml:snakeyaml")

    // Testing (real PostgreSQL 19 via Testcontainers, never H2)
    testAnnotationProcessor(platform("io.micronaut.platform:micronaut-platform:$micronautPlatformVersion"))
    testAnnotationProcessor("io.micronaut.data:micronaut-data-processor")
    testAnnotationProcessor("io.micronaut.serde:micronaut-serde-processor")
    testImplementation(platform("org.testcontainers:testcontainers-bom:$testcontainersVersion"))
    testImplementation("io.micronaut.test:micronaut-test-junit5")
    testImplementation("org.assertj:assertj-core")
    testImplementation("org.mockito:mockito-core")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
}

application {
    mainClass = "ai.intellistream.chat.ChatApplication"
}

tasks.named<ShadowJar>("shadowJar") {
    archiveBaseName.set("intellistream-chat-micronaut")
    archiveClassifier.set("all")
    mergeServiceFiles()
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-parameters")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    maxHeapSize = "1g"
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djdk.httpclient.allowRestrictedHeaders=origin")
}
