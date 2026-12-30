import java.io.File

plugins {
    java
}

group = "ym.glance"
version = "1.0.1"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

repositories {
    mavenLocal()
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.270-stable")
    compileOnly("com.zaxxer:HikariCP:7.0.2")

    testImplementation("io.papermc.paper:paper-api:26.3.build.270-stable")
    testImplementation("com.zaxxer:HikariCP:7.0.2")
    testImplementation("org.xerial:sqlite-jdbc:3.50.3.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(25)
    options.compilerArgs.add("-Xlint:deprecation")
}

tasks.processResources {
    inputs.property("pluginVersion", project.version.toString())
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        expand("version" to project.version.toString())
    }
}

tasks.jar {
    archiveBaseName.set("Glance")
}

val asciiTestMirrorDir = layout.dir(provider {
    File(System.getProperty("java.io.tmpdir"), "glance-gradle-test-cp")
})

val syncAsciiTestClasspath by tasks.registering(Sync::class) {
    dependsOn(tasks.classes, tasks.testClasses)
    into(asciiTestMirrorDir)
    into("main-classes") { from(sourceSets.main.get().output.classesDirs) }
    into("main-resources") { from(sourceSets.main.get().output.resourcesDir) }
    into("test-classes") { from(sourceSets.test.get().output.classesDirs) }
    into("test-resources") { from(sourceSets.test.get().output.resourcesDir) }
}

tasks.test {
    useJUnitPlatform()
    System.getProperty("glance.test.planDb")?.let { systemProperty("glance.test.planDb", it) }
    testLogging { showStandardStreams = true }
    if (projectDir.absolutePath.any { it.code > 127 }) {
        dependsOn(syncAsciiTestClasspath)
        val mirrorRoot = asciiTestMirrorDir.get().asFile
        val externalDeps = configurations.testRuntimeClasspath.get()
        testClassesDirs = files(File(mirrorRoot, "test-classes"))
        classpath = files(
            File(mirrorRoot, "main-classes"),
            File(mirrorRoot, "main-resources"),
            File(mirrorRoot, "test-classes"),
            File(mirrorRoot, "test-resources"),
            externalDeps
        )
    }
}

tasks.register<JavaExec>("previewWeb") {
    dependsOn(tasks.classes, tasks.testClasses)
    mainClass.set("ym.glance.PreviewServer")
    classpath = sourceSets.test.get().runtimeClasspath
    System.getProperty("preview.port")?.let { systemProperty("preview.port", it) }
    System.getProperty("preview.planDb")?.let { systemProperty("preview.planDb", it) }
    standardInput = System.`in`
}
