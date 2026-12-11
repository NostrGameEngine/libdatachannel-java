plugins {
    `java-library`
    signing
    `maven-publish`
}

val libdatachannelGroupOverride = (
    findProperty("libdatachannel.group-override") as String?
        ?: System.getenv("LIBDATACHANNEL_JAVA_GROUP_OVERRIDE")
    )
    ?.takeIf { it.isNotBlank() }

group = libdatachannelGroupOverride ?: "tel.schich"

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11

    withSourcesJar()
    withJavadocJar()

    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

tasks.test {
    useJUnitPlatform()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(11)
    options.compilerArgs.addAll(
        listOf(
            "-Xlint:deprecation",
            "-Xlint:unchecked",
        )
    )
}

val releaseCandidate = providers.gradleProperty("releaseCandidate").map { it.toBoolean() }.getOrElse(false)
val development = !releaseCandidate && System.getenv("GITHUB_EVENT_NAME") != "release"

repositories {
    if (development) {
        mavenLocal()
        maven("https://central.sonatype.com/repository/maven-snapshots/") {
            mavenContent { snapshotsOnly() }
        }
        maven("https://maven.ngengine.org/snapshots/") {
            content { includeGroupByRegex("""org\.ngengine(\..*)?""") }
            mavenContent { snapshotsOnly() }
        }
    }
    if (development || releaseCandidate) {
        maven("https://maven.ngengine.org/staging/") {
            content { includeGroupByRegex("""org\.ngengine(\..*)?""") }
            mavenContent { releasesOnly() }
        }
    }
    mavenCentral()
}

tasks.withType<Jar>().configureEach {
    from(rootProject.file("LICENSE")) { into("META-INF/licenses/libdatachannel-java") }
    from(rootProject.file("licenses")) { into("META-INF/licenses") }
    from(rootProject.file("SOURCE-NOTICES.txt")) { into("META-INF") }
}

dependencies {
    compileOnly(libs.jdtAnnotations)

    testImplementation(libs.junitJupiter)
}

publishing {
    repositories {
        if (releaseCandidate) {
            maven {
                name = "ngeStaging"
                url = uri("https://maven.ngengine.org/staging/")
                credentials(PasswordCredentials::class)
            }
            return@repositories
        }
        maven {
            name = Constants.SNAPSHOTS_REPO
            url = uri("https://central.sonatype.com/repository/maven-snapshots/")
            credentials(PasswordCredentials::class)
        }
        maven {
            name = Constants.RELEASES_REPO
            url = layout.buildDirectory.dir("repo").get().asFile.toURI()
        }
    }

    publications {
        register<MavenPublication>("maven") {
            if (libdatachannelGroupOverride != null) {
                groupId = libdatachannelGroupOverride
            }
            artifactId = project.name
            from(components["java"])

            pom {
                name = artifactId
                description = project.description
                url = "https://github.com/NostrGameEngine/libdatachannel-java"
                licenses {
                    license {
                        name = "Mozilla Public License 2.0"
                        url = "https://www.mozilla.org/en-US/MPL/2.0/"
                    }
                }
                developers {
                    developer {
                        id.set("pschichtel")
                        name.set("Phillip Schichtel")
                        email.set("phillip@schich.tel")
                    }
                    developer {
                        id.set("faithcaio")
                    }
                }
                scm {
                    url.set("https://github.com/NostrGameEngine/libdatachannel-java")
                    connection.set("scm:git:https://github.com/NostrGameEngine/libdatachannel-java.git")
                    developerConnection.set("scm:git:ssh://git@github.com/NostrGameEngine/libdatachannel-java.git")
                }
            }
        }
    }
}

private fun readSigningEnv(vararg names: String): String? = names
    .asSequence()
    .mapNotNull { name -> System.getenv(name)?.ifBlank { null }?.trim() }
    .firstOrNull()

private val signingKey = readSigningEnv("SIGNING_KEY", "GPG_PRIVATE_KEY")
private val signingKeyPassword = readSigningEnv("SIGNING_KEY_PASSWORD", "GPG_PASSPHRASE") ?: ""

when {
    signingKey != null -> {
        logger.lifecycle("Received a signing key, using in-memory pgp keys!")
        signing {
            useInMemoryPgpKeys(signingKey, signingKeyPassword)
            sign(publishing.publications)
        }
    }
    !Constants.CI -> {
        logger.lifecycle("Not running in CI, using the gpg command!")
        signing {
            useGpgCmd()
            sign(publishing.publications)
        }
    }
    else -> {
        logger.lifecycle("Not signing artifacts!")
    }
}
