plugins {
    java
    id("io.micronaut.application") version "5.1.0"
    id("io.micronaut.aot") version "5.1.0"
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

val micronautPlatformVersion = "5.2.10"
val commonmarkVersion = "0.31.0"
val luceneVersion = "10.5.2"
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
// templates during incremental migration so there is a single source of truth.
// NOTE(Phase 5/8): root :buildAssets currently bundles root's STOMP shared-stomp.js into
// chat/conversation.bundle.min.js; before Micronaut serves Thymeleaf pages in bundled mode,
// Phase 5/8 switches the bundle inputs to Micronaut's native JSON-over-WebSocket shared-stomp.js.
tasks.named<ProcessResources>("processResources") {
    dependsOn(":buildAssets")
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
    runtimeOnly("org.postgresql:postgresql")

    // Security: OAuth2/OIDC + Bearer JWT + Session
    implementation("io.micronaut.security:micronaut-security-oauth2")
    implementation("io.micronaut.security:micronaut-security-jwt")
    implementation("io.micronaut.security:micronaut-security-session")

    // Views (Thymeleaf 3.1) + Email + Metrics
    implementation("io.micronaut.views:micronaut-views-thymeleaf")
    implementation("io.micronaut.email:micronaut-email-javamail")
    implementation("io.micronaut.micrometer:micronaut-micrometer-core")

    // Domain libraries (unchanged from Spring Boot app)
    implementation("org.commonmark:commonmark:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-gfm-tables:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-autolink:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:$commonmarkVersion")
    implementation("org.jsoup:jsoup:1.23.2")
    implementation("org.apache.lucene:lucene-core:$luceneVersion")
    implementation("org.apache.lucene:lucene-analysis-common:$luceneVersion")
    implementation("org.apache.lucene:lucene-queryparser:$luceneVersion")
    implementation("org.apache.lucene:lucene-highlighter:$luceneVersion")
    implementation("org.apache.tika:tika-core:4.1.0")

    // Logging + YAML config
    runtimeOnly("ch.qos.logback:logback-classic")
    runtimeOnly("org.yaml:snakeyaml")

    // Testing (real Postgres 18 via Testcontainers, never H2)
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

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-parameters")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    maxHeapSize = "1g"
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djdk.httpclient.allowRestrictedHeaders=origin")
}
