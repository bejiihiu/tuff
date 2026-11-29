import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import io.papermc.paperweight.tasks.RebuildGitPatches

plugins {
    java // TODO java launcher tasks
    id("io.papermc.paperweight.patcher") version "2.0.0-beta.24"
}

paperweight {
    filterPatches = false
    upstreams.paper {
        ref = providers.gradleProperty("paperRef")

        patchFile {
            path = "paper-server/build.gradle.kts"
            outputFile = file("tuff-server/build.gradle.kts")
            patchFile = file("tuff-server/build.gradle.kts.patch")
        }
        patchFile {
            path = "paper-api/build.gradle.kts"
            outputFile = file("tuff-api/build.gradle.kts")
            patchFile = file("tuff-api/build.gradle.kts.patch")
        }
        patchFile {
            path = "paper-checkstyle/build.gradle.kts"
            outputFile = file("tuff-checkstyle/build.gradle.kts")
            patchFile = file("tuff-checkstyle/build.gradle.kts.patch")
        }
        patchDir("paperApi") {
            upstreamPath = "paper-api"
            excludes = setOf("build.gradle.kts")
            patchesDir = file("tuff-api/paper-patches")
            outputDir = file("paper-api")
        }
        patchDir("paperCheckstyle") {
            upstreamPath = "paper-checkstyle"
            excludes = setOf("build.gradle.kts")
            patchesDir = file("tuff-checkstyle/paper-patches")
            outputDir = file("paper-checkstyle")
        }
        patchDir("paperCheckstyleConfig") {
            upstreamPath = ".checkstyle"
            patchesDir = file("tuff-checkstyle/config-patches")
            outputDir = file(".checkstyle")
        }
    }
}

val paperMavenPublicUrl = "https://repo.papermc.io/repository/maven-public/"

// coverage is report-only and opt-in. without -Pcoverage no agent is attached and tests run at
// their normal speed; ci passes the flag so the same test run also writes execution data.
val coverageRequested = providers.gradleProperty("coverage").isPresent
val coverageModules = setOf("tuff-compute", "tuff-threads", "tuff-api", "tuff-server")

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "maven-publish")
    apply(plugin = "io.papermc.paperweight.paper-checkstyle")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    repositories {
        mavenCentral()
        maven(paperMavenPublicUrl)
    }

    dependencies {
        "checkstyle"(project(":tuff-checkstyle"))
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
    tasks.withType<JavaCompile>().configureEach  {
        options.encoding = Charsets.UTF_8.name()
        options.release = 25
        options.isFork = true
    }
    tasks.withType<Javadoc>().configureEach  {
        options.encoding = Charsets.UTF_8.name()
    }
    tasks.withType<ProcessResources>().configureEach  {
        filteringCharset = Charsets.UTF_8.name()
    }
    tasks.withType<Test>().configureEach  {
        testLogging {
            showStackTraces = true
            exceptionFormat = TestExceptionFormat.FULL
            events(TestLogEvent.STANDARD_OUT)
        }
    }

    if (name in coverageModules) {
        // report-only on purpose: jacocoTestReport is not wired into check, nothing here can fail
        // a build, and without -Pcoverage the agent stays off the test jvm entirely.
        apply(plugin = "jacoco")
        extensions.configure<JacocoPluginExtension> {
            // 0.8.14 is the first release that officially reads java 25 class files (major 69);
            // older agents blow up on the first instrumented class.
            toolVersion = "0.8.14"
        }
        tasks.withType<Test>().configureEach {
            extensions.configure<JacocoTaskExtension> {
                isEnabled = coverageRequested
                // tuff-server also runs the whole upstream paper suite. instrumenting only our own
                // classes keeps the overhead and the exec file proportional to code we own.
                includes = listOf("kz.bejiihiu.tuff.*")
            }
        }
        tasks.withType<JacocoReport>().configureEach {
            reports {
                xml.required = true
                html.required = true
            }
            val main = project.extensions.getByType<SourceSetContainer>()["main"]
            classDirectories.setFrom(main.output.classesDirs.asFileTree.matching { include("kz/bejiihiu/tuff/**") })
            sourceDirectories.setFrom(
                files(main.allSource.srcDirs).asFileTree.matching { include("kz/bejiihiu/tuff/**") }
            )
        }
    }

    extensions.configure<PublishingExtension> {
        repositories {
            // GitHub Packages: owner/repo path stays the same for every package of this repo.
            // Credentials resolve from gradle properties tuffUsername / tuffPassword.
            // In GitHub Actions pass -PtuffUsername=${{ github.actor }} -PtuffPassword=${{ secrets.GITHUB_TOKEN }}
            maven("https://maven.pkg.github.com/bejiihiu/tuff") {
                name = "tuff"
                credentials(PasswordCredentials::class)
            }
            mavenLocal()
        }
    }
}

// one entry point for local runs and ci: ./gradlew coverageReport -Pcoverage
tasks.register("coverageReport") {
    group = "verification"
    description = "Writes the jacoco html and xml report for the tuff modules (needs -Pcoverage)."
    dependsOn(coverageModules.map { "$it:jacocoTestReport" })
    // local val on purpose: a task action that reads a script property captures the script and the
    // configuration cache refuses to serialise that.
    val recorded = coverageRequested
    doFirst {
        if (!recorded) {
            throw GradleException(
                "coverageReport needs -Pcoverage: the tests have to record execution data first. " +
                    "Run ./gradlew coverageReport -Pcoverage"
            )
        }
    }
}

tasks.register("printMinecraftVersion") {
    doLast {
        println(providers.gradleProperty("mcVersion").get().trim())
    }
}

tasks.register("printPaperVersion") {
    doLast {
        println(project.version)
    }
}
