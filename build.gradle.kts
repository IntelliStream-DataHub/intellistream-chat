plugins {
    java
    id("org.springframework.boot") version "4.1.2"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "ai.intellistream"
version = "1.0.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// Generates META-INF/build-info.properties, which Boot exposes as a BuildProperties bean.
// This is where the About dialog gets the version and build time from, so the number a user
// reads in the UI is the one Gradle stamped rather than a constant someone forgot to bump.
springBoot {
    buildInfo()
}

repositories {
    mavenCentral()
}

val commonmarkVersion = "0.31.0"
val testcontainersVersion = "2.0.5"
val luceneVersion = "10.5.2"

dependencyManagement {
    imports {
        mavenBom("org.testcontainers:testcontainers-bom:$testcontainersVersion")
    }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-websocket")
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")
    implementation("org.thymeleaf.extras:thymeleaf-extras-springsecurity6")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-client")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    implementation("org.springframework.security:spring-security-messaging")
    implementation("org.springframework.boot:spring-boot-starter-mail")
    implementation("org.springframework.boot:spring-boot-starter-actuator")

    runtimeOnly("org.postgresql:postgresql")
    implementation("org.springframework.boot:spring-boot-flyway")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")

    implementation("org.commonmark:commonmark:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-gfm-tables:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-autolink:$commonmarkVersion")
    // The composer has always had a strikethrough button that wraps the selection in ~~,
    // but without this extension the tildes rendered literally. See MarkdownRenderer.
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:$commonmarkVersion")

    implementation("org.jsoup:jsoup:1.23.2")

    implementation("org.apache.lucene:lucene-core:$luceneVersion")
    implementation("org.apache.lucene:lucene-analysis-common:$luceneVersion")
    implementation("org.apache.lucene:lucene-queryparser:$luceneVersion")
    implementation("org.apache.lucene:lucene-highlighter:$luceneVersion")

    // Streaming multipart parser (used for attachment uploads; bypasses Spring's MultipartResolver
    // for the upload endpoint so we never buffer the file).

    // Apache Tika for MIME sniffing on attachment uploads. tika-core only — the full
    // distribution drags in PDFBox, POI, and a half-dozen other parsers we don't need
    // (the goal is "what type are these bytes really?", not "extract text from PDF").
    // Replaces URLConnection.guessContentTypeFromStream which only knew ~10 magic-byte
    // families and mis-typed common formats (HEIC, AVIF, modern Office files, polyglot
    // PNG-with-HTML payloads).
    implementation("org.apache.tika:tika-core:4.1.0")

    // Optional Vault / OpenBao secret backend. The processor talks to Vault's HTTP KV-v2
    // endpoint directly with Spring's RestClient — no spring-vault-core / spring-cloud-vault
    // dependency, both of which currently target Spring Framework 6 and don't link cleanly
    // against Spring 7 (Boot 4 brings in Spring 7's pruned RestTemplate constructors). The
    // surface we use is small enough that a 60-line implementation is cheaper than chasing
    // the upstream library's release schedule.

    // Lombok generates entity boilerplate (getters/setters/no-arg ctors). Compile-only +
    // annotation processor so no Lombok bytecode lands on the runtime classpath.
    compileOnly("org.projectlombok:lombok:1.18.48")
    annotationProcessor("org.projectlombok:lombok:1.18.48")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    // Testcontainers 2.x prefixed every module artifact (postgresql -> testcontainers-postgresql).
    // The BOM still resolves the versions; only the artifact ids changed.
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-vault")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testCompileOnly("org.projectlombok:lombok:1.18.48")
    testAnnotationProcessor("org.projectlombok:lombok:1.18.48")
}

// JS/CSS bundling (Closure Compiler / Closure Stylesheets) — declarative bundles built from
// manifest files; see assets.gradle and ASSETS.md. Kept in Groovy so it stays line-for-line
// comparable with the datahub-console original it was ported from.
// Measure what this machine does, in one command:
//
//   ./gradlew benchmark
//   ./gradlew benchmark -Pconns=400 -Pduration=60
//
// Drives real WebSocket clients through the full write path and prints messages/second,
// latency and peak resource use. Needs the compose stack up (podman compose up -d) and
// nothing else on 127.0.0.1:8080. The published numbers and the method are in scalability.md.
tasks.register<Exec>("benchmark") {
    group = "verification"
    description = "Benchmark message throughput on this machine (needs podman compose up -d)"
    dependsOn("bootJar")
    workingDir = projectDir
    commandLine("./benchmark/self-test.sh")
    environment("CONNS", (project.findProperty("conns") ?: "200").toString())
    environment("DURATION", (project.findProperty("duration") ?: "30").toString())
    project.findProperty("kcHost")?.let { environment("KC_HOST", it.toString()) }
}

apply(from = "assets.gradle")

tasks.withType<Test> {
    useJUnitPlatform()
    // The integration suite keeps ~30 distinct Spring contexts alive in the test-context cache,
    // each with its own Hibernate SessionFactory, Hikari pool and Lucene IndexWriter. That is
    // comfortably past Gradle's 512 MB default for a test worker, and the symptom when it tips
    // over is not "out of memory" anywhere in the report — it is a handful of unrelated ITs
    // failing to load their ApplicationContext, which reads like a code defect and isn't one.
    maxHeapSize = "2g"
}

// Auto-activate the dev profile when running via Gradle so plain `./gradlew bootRun`
// picks up the maintainer's local LAN config (server.address, Keycloak issuer-uri,
// allowed-origins). Tests and `java -jar build/libs/...` are unaffected — the dev
// profile only activates here.
tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    if (System.getenv("SPRING_PROFILES_ACTIVE").isNullOrBlank()) {
        args("--spring.profiles.active=dev")
    }
}
