import io.github.danielliu1123.deployer.PublishingType
import org.gradle.kotlin.dsl.support.serviceOf
import tel.schich.dockcross.execute.DockerRunner
import tel.schich.dockcross.execute.NonContainerRunner
import tel.schich.dockcross.execute.RemoteSshRunner
import tel.schich.dockcross.tasks.DockcrossRunTask
import java.net.URI
import java.nio.file.Files

plugins {
    id("tel.schich.libdatachannel.convention.common")
    alias(libs.plugins.dockcross)
    alias(libs.plugins.mavenDeployer)
}

tasks.wrapper {
    distributionType = Wrapper.DistributionType.ALL
}

apply(from = "gradle/nge-release-repositories.gradle")

fun extractLibDataChannelVersion(): String {
    val regex = """#define\s+RTC_VERSION\s+"([^"]+)"""".toRegex()
    val headerPath = project.layout.projectDirectory
        .file("jni/libdatachannel/include/rtc/version.h")
        .asFile.toPath()
    val headerContent = Files.readString(headerPath)
    val match = regex.find(headerContent) ?: return "unknown"

    return match.groupValues[1]
}

val releaseCandidate = providers.gradleProperty("releaseCandidate").map { it.toBoolean() }.getOrElse(false)

fun produceVersion(): String {
    val libDataChannelVersion = extractLibDataChannelVersion()
    if (releaseCandidate) {
        val tag = System.getenv("GITHUB_REF_NAME")?.takeIf { it.endsWith("-RC") }
        val candidateVersion = providers.gradleProperty("releaseVersion").orNull
            ?: tag?.removePrefix("v")?.removeSuffix("-RC")
        val pattern = Regex("""${Regex.escape(libDataChannelVersion)}(?:\.\d+|\.nge\d+)?""")
        require(candidateVersion != null && pattern.matches(candidateVersion)) {
            "Set -PreleaseVersion to a final version matching bundled libdatachannel ($libDataChannelVersion)."
        }
        return candidateVersion
    }
    if (System.getenv("GITHUB_EVENT_NAME") == "release") {
        val releaseVersion = System.getenv("GITHUB_REF")?.removePrefix("refs/tags/")?.removePrefix("v")
        val pattern = Regex("""${Regex.escape(libDataChannelVersion)}(?:\.\d+|\.nge\d+)?""")
        require(releaseVersion != null && pattern.matches(releaseVersion)) {
            "The GitHub release version must match the bundled libdatachannel version ($libDataChannelVersion)."
        }
        return releaseVersion
    }
    val hasTags = try {
        project.providers.exec {
            commandLine("git", "tag")
        }.standardOutput.asText.get().trim().isNotEmpty()
    } catch (e: Exception) {
        false
    }
    val defaultVersion = "$libDataChannelVersion.0-SNAPSHOT"
    if (!hasTags) {
        return defaultVersion
    }
    val describeOutput = try {
        project.providers.exec {
            commandLine("git", "describe", "--tags")
        }.standardOutput.asText.get().trim().removePrefix("v")
    } catch (e: Exception) {
        ""
    }

    if (describeOutput.isEmpty()) {
        return defaultVersion
    }
    val parts = describeOutput.split("-", limit = 2)
    val tagVersion = parts[0]
    return if (parts.size > 1) {
        if (tagVersion.startsWith(libDataChannelVersion)) {
            val versionParts = tagVersion.split('.').toMutableList()
            val lastPart = versionParts.last()
            if (lastPart.all(Char::isDigit)) {
                versionParts[versionParts.size - 1] = lastPart.toInt().inc().toString()
                versionParts.joinToString(".") + "-SNAPSHOT"
            } else {
                "$tagVersion-SNAPSHOT"
            }
        } else {
            defaultVersion
        }
    } else {
        if (tagVersion.startsWith(libDataChannelVersion)) {
            tagVersion
        } else {
            throw GradleException("The version derived from the latest git tag is conflicting with libdatachannel!")
        }
    }
}

version = produceVersion()
val isSnapshot = version.toString().endsWith("-SNAPSHOT")

// Allow overriding Maven group via env var or Gradle property.
// If set and non-empty, this value is forced for project + all publications.
val libdatachannelGroupOverride = (
    project.findProperty("libdatachannel.group-override") as String?
        ?: System.getenv("LIBDATACHANNEL_JAVA_GROUP_OVERRIDE")
    )
    ?.takeIf { it.isNotBlank() }
if (libdatachannelGroupOverride != null) {
    allprojects {
        group = libdatachannelGroupOverride
    }
}

description = "${project.name} is a binding to the libdatachannel that feels native to Java developers."

val currentVersion by tasks.registering(DefaultTask::class) {
    doLast {
        println(version)
    }
}

val archDetectConfiguration = configurations.register(Constants.ARCH_DETECT_CONFIG) {
    isCanBeConsumed = true
}

val androidConfiguration = configurations.register(Constants.ANDROID_CONFIG) {
    isCanBeConsumed = true
}

val iosConfiguration = configurations.register(Constants.IOS_CONFIG) {
    isCanBeConsumed = true
}

val jniPath = project.layout.projectDirectory.dir("jni")
tasks.compileJava.configure {
    val annotationProcessorArgs = listOf(
        "generate.jni.headers" to "true",
        "generate.cache.mode.default" to "EAGER_PERSISTENT",
    ).map { "-A${it.first}=${it.second}" }
    options.compilerArgs.addAll(annotationProcessorArgs)
    options.headerOutputDirectory = jniPath.dir("generated")
}

val nativeSourcesArchive = layout.buildDirectory.file("source-archives/libdatachannel-native-sources.zip")
val packageNativeSources by tasks.registering(Exec::class) {
    group = "build"
    description = "Packages the current binding and initialized native source trees with their hashes"
    dependsOn(tasks.compileJava)
    outputs.file(nativeSourcesArchive)
    // Git state and generated JNI inputs must be checked even after a previous archive.
    outputs.upToDateWhen { false }
    commandLine("python3", "tools/package_native_sources.py", "--root", projectDir,
        "--output", nativeSourcesArchive.get().asFile)
}

val verifyReleaseSources by tasks.registering(Exec::class) {
    group = "verification"
    dependsOn(tasks.compileJava)
    commandLine("python3", "tools/package_native_sources.py", "--root", projectDir,
        "--check-clean")
}

allprojects {
    plugins.withId("maven-publish") {
        tasks.withType<PublishToMavenRepository>().configureEach {
            if (!isSnapshot) dependsOn(verifyReleaseSources)
        }
        extensions.configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                artifact(nativeSourcesArchive) {
                    classifier = "native-sources"
                    extension = "zip"
                    builtBy(packageNativeSources)
                }
            }
        }
    }
}

val nativeGroup = "native"
val ci = System.getenv("CI") != null
val buildReleaseBinaries = project.findProperty("libdatachannel.build-release-binaries")
    ?.toString()
    ?.ifEmpty { null }
    ?.toBooleanStrictOrNull()
    ?: !project.version.toString().endsWith("-SNAPSHOT")
val enableNativeHardening = project.findProperty("libdatachannel.native-hardening")
    ?.toString()
    ?.ifEmpty { null }
    ?.toBooleanStrictOrNull()
    ?: true

fun DockcrossRunTask.configureSshRemoteBuild(target: BuildTarget) {
    if (!ci) {
        return
    }

    fun findTarget(scope: String?): URI? {
        return project.findProperty("libdatachannel${scope?.let { ".$it" }.orEmpty()}.ssh-target")
            ?.toString()
            ?.let(::URI)
    }

    val sshTarget = findTarget(scope = target.classifier)
        ?: findTarget(scope = target.family)
        ?: findTarget(scope = null)
        ?: return

    val sshRunner = RemoteSshRunner(sshTarget) {
        add("--exclude", "**/.git")
        // this intentionally only includes the root-.gitignore, so that the generated jni files are included
        add("--filter=.- .gitignore")
    }
    runner(sshRunner)
    image = ""
}

fun DockcrossRunTask.baseConfigure(outputTo: Directory, target: BuildTarget) {
    group = nativeGroup
    dockcrossTag = "20250109-7bf589c"

    inputs.file(project.layout.projectDirectory.file("jni/build.sh"))

    when {
        target.image == null -> {
            image = "dummy"
        }
        '/' in target.image || ':' in target.image -> {
            val parts = target.image.split(':', limit = 2)
            dockcrossRepository = parts[0]
            dockcrossTag = if (parts.size == 2) {
                parts[1]
            } else {
                "latest"
            }
            image = "dummy"
        }
        else -> {
            image = target.image
        }
    }

    inputs.dir(jniPath)

    dependsOn(tasks.compileJava)

    output = outputTo.dir("native")
    extraEnv.putAll(target.env)
    extraEnv.put("JOBS", project.gradle.startParameter.maxWorkerCount.toString())
    extraEnv.put("RELATIVE_PROJECT_PATH", output.get().asFile.toPath().relativize(jniPath.asFile.toPath()).toString())
    extraEnv.put("PROJECT_VERSION", project.version.toString())
    extraEnv.put("PROJECT_BUILD_TYPE", if (buildReleaseBinaries) "Release" else "Debug")
    extraEnv.put("ENABLE_HARDENING", if (enableNativeHardening) "ON" else "OFF")
    extraEnv.put("TARGET_FAMILY", target.family)
    extraEnv.put("TARGET_CLASSIFIER", target.classifier)
    target.image?.let {
        extraEnv.put("TARGET_IMAGE", it)
    }

    script = listOf(listOf("bash", "../../../../jni/build.sh"))

    configureSshRemoteBuild(target)
}

fun Jar.baseConfigure(compileTask: TaskProvider<DockcrossRunTask>, buildOutputDir: Directory) {
    group = nativeGroup

    dependsOn(compileTask)

    from(buildOutputDir) {
        include("native/libdatachannel-java.so")
        include("native/libdatachannel-java.dll")
        include("native/libdatachannel-java.dylib")
        includeEmptyDirs = false
        eachFile {
            val fileName = relativeSourcePath.lastName
            if (fileName == "libdatachannel-java.so" || fileName == "libdatachannel-java.dll" || fileName == "libdatachannel-java.dylib") {
                return@eachFile
            }
            relativePath = RelativePath.parse(true, "native/$fileName")
        }
    }
}

val dockcrossOutputDir: Directory = project.layout.buildDirectory.get().dir("dockcross")
val nativeForHostOutputDir: Directory = dockcrossOutputDir.dir("host")
val allocatorDiagnosticsEnabled = providers.gradleProperty("nativeAllocatorDiagnostics")
    .map { it.toBooleanStrict() }.orElse(false)
val compileNativeForHost by tasks.registering(DockcrossRunTask::class) {
    baseConfigure(nativeForHostOutputDir, BuildTarget(image = null, family = "host", classifier = "host"))
    script = listOf(listOf(providers.environmentVariable("LIBDATACHANNEL_BASH").orElse("bash").get(),
        "../../../../jni/build.sh"))
    unsafeWritableMountSource = true
    runner(NonContainerRunner)
    extraEnv.put("BUILD_JNI_TESTS", "ON")
    extraEnv.put("ALLOCATOR_DIAGNOSTICS", if (allocatorDiagnosticsEnabled.get()) "ON" else "OFF")
    inputs.property("allocatorDiagnostics", allocatorDiagnosticsEnabled)
}

val packageNativeForHost by tasks.registering(Jar::class) {
    baseConfigure(compileNativeForHost, nativeForHostOutputDir)
    archiveClassifier = "host"
    if (System.getProperty("os.name").lowercase().contains("mac")) {
        val nativeChecker = project.layout.projectDirectory.file("tools/verify_macos_native.py")
        val nativeArchitecture = when (System.getProperty("os.arch")) {
            "aarch64", "arm64" -> "arm64"
            else -> "x86_64"
        }
        val execOps = project.serviceOf<ExecOperations>()
        inputs.file(nativeChecker)
        doLast {
            execOps.exec {
                commandLine("python3", nativeChecker.asFile, nativeArchitecture, archiveFile.get().asFile)
            }
        }
    }
}

data class BuildTarget(
    val image: String?,
    val family: String,
    val classifier: String,
    val env: Map<String, String> = emptyMap(),
    val args: List<String> = emptyList(),
    val outputTo: NamedDomainObjectProvider<Configuration> = archDetectConfiguration,
)

fun androidTarget(abi: String) = BuildTarget(
    image = "ghcr.io/pschichtel/cross-build/android:20250620-f1c8ddd",
    family = "android",
    classifier = "${Constants.ANDROID_CLASSIFIER_PREFIX}$abi",
    env = mapOf("ANDROID_ABI" to abi),
    outputTo = androidConfiguration,
)

fun macosTarget(classifier: String, arch: String) = BuildTarget(
    image = "ghcr.io/pschichtel/cross-build/osx:20250620-f1c8ddd",
    family = "macos",
    classifier = "${Constants.MACOS_CLASSIFIER_PREFIX}$classifier",
    env = mapOf("OSXCROSS_HOST" to "$arch-apple-darwin23.6"),
)

val targets = listOf(
    BuildTarget(
        image = "linux-x64",
        family = "linux",
        classifier = "x86_64",
    ),
//    BuildTarget(
//        image = "linux-x86",
//        family = "linux",
//        classifier = "x86_32",
//    ),
    BuildTarget(
        image = "linux-arm64",
        family = "linux",
        classifier = "aarch64",
    ),
    BuildTarget(
        image = "windows-static-x64",
        family = "windows",
        classifier = "${Constants.WINDOWS_CLASSIFIER_PREFIX}x86_64",
    ),
//    BuildTarget(
//        image = "windows-static-x86",
//        family = "windows",
//        classifier = "${Constants.WINDOWS_CLASSIFIER_PREFIX}x86_32",
//    ),
    androidTarget(abi = "armeabi-v7a"),
    androidTarget(abi = "arm64-v8a"),
    androidTarget(abi = "x86"),
    androidTarget(abi = "x86_64"),
    macosTarget(classifier = "arm64", arch = "aarch64"),
    macosTarget(classifier = "x86_64", arch = "x86_64"),
)

val packageNativeAll by tasks.registering(DefaultTask::class) {
    group = nativeGroup
}

var previousCompileNative: TaskProvider<DockcrossRunTask>? = null
for (target in targets) {
    val outputDir: Directory = dockcrossOutputDir.dir(target.classifier)
    val taskSuffix = target.classifier.split("[_-]".toRegex())
        .joinToString(separator = "") { it.lowercase().replaceFirstChar(Char::uppercaseChar) }
    val prebuiltPath = project.findProperty("libdatachannel.${target.classifier}.prebuilt-path")
        ?.toString()
        ?.ifBlank { null }
        ?.let { project.file(it) }
    val prebuiltNativeFiles = prebuiltPath?.let { path ->
        project.fileTree(path.parentFile) {
            include(path.name)
        }
    }

    val packageTaskName = "packageNativeFor$taskSuffix"
    val packageNative = if (prebuiltPath == null) {
        val compileNative = tasks.register("compileNativeFor$taskSuffix", DockcrossRunTask::class) {
            baseConfigure(outputDir, target)
            unsafeWritableMountSource = true
            containerName = "dockcross-${project.name}-${target.classifier}"
        }


        if (ci) {
            val previous = previousCompileNative
            compileNative {
                if (target.image == null) {
                    runner(NonContainerRunner)
                } else {
                    runner(DockerRunner())
                }
                if (previous != null) {
                    mustRunAfter(previous)
                }

                if (target.image != null) {
                    val execOps = project.serviceOf<ExecOperations>()
                    doLast {
                        execOps.exec {
                            commandLine("docker", "image", "prune", "-af")
                        }
                    }
                }
            }

            previousCompileNative = compileNative
        }

        tasks.register(packageTaskName, Jar::class) {
            baseConfigure(compileNative, outputDir)
            archiveClassifier = target.classifier
        }
    } else {
        tasks.register(packageTaskName, Jar::class) {
            group = nativeGroup
            from(requireNotNull(prebuiltNativeFiles)) {
                includeEmptyDirs = false
                eachFile {
                    val fileName = when (target.family) {
                        "macos" -> "libdatachannel-java.dylib"
                        "windows" -> "libdatachannel-java.dll"
                        else -> "libdatachannel-java.so"
                    }
                    val outputName = if (relativeSourcePath.lastName == prebuiltPath.name) {
                        fileName
                    } else {
                        relativeSourcePath.lastName
                    }
                    relativePath = RelativePath.parse(true, "native/$outputName")
                }
            }
            archiveClassifier = target.classifier

            doFirst {
                if (!prebuiltPath.exists()) {
                    throw GradleException("Prebuilt binary for $target does not exist: $prebuiltPath")
                }
                if (target.family != "macos") {
                    project.serviceOf<ExecOperations>().exec {
                        commandLine("cmake", "-DINPUT_FILE=${prebuiltPath.absolutePath}",
                            "-DPLATFORM=${if (target.family == "windows") "Windows" else "Linux"}",
                            "-DNM_TOOL=nm", "-DOBJDUMP_TOOL=objdump", "-P",
                            rootProject.file("jni/cmake/verify_private_dependencies.cmake").absolutePath)
                    }
                }
            }
        }
    }

    if (target.family == "macos") {
        val nativeChecker = project.layout.projectDirectory.file("tools/verify_macos_native.py")
        val nativeArchitecture = target.classifier.removePrefix("macos-")
        val execOps = project.serviceOf<ExecOperations>()
        packageNative.configure {
            inputs.file(nativeChecker)
            doFirst {
                execOps.exec {
                    if (prebuiltPath == null) {
                        commandLine("python3", nativeChecker.asFile, nativeArchitecture, outputDir.dir("native").asFile)
                    } else {
                        commandLine(listOf("python3", nativeChecker.asFile, nativeArchitecture,
                            prebuiltPath.absoluteFile, "--prebuilt") +
                            prebuiltNativeFiles!!.files.sortedBy { it.path }.map { it.absolutePath })
                    }
                }
            }
            doLast {
                execOps.exec {
                    commandLine("python3", nativeChecker.asFile, nativeArchitecture, archiveFile.get().asFile)
                }
            }
        }
    }

    publishing.publications.withType<MavenPublication>().configureEach {
        artifact(packageNative)
    }

    packageNativeAll.configure {
        dependsOn(packageNative)
    }

    artifacts.add(target.outputTo.name, packageNative)
}

val iosOutputDir: Directory = dockcrossOutputDir.dir("ios")
val iosPrebuiltPath = project.findProperty("libdatachannel.ios.prebuilt-path")
    ?.toString()
    ?.ifBlank { null }
    ?.let { project.file(it) }
val compileNativeForIos by tasks.registering(DockcrossRunTask::class) {
    baseConfigure(
        iosOutputDir,
        BuildTarget(
            image = null,
            family = "ios",
            classifier = "ios",
            outputTo = iosConfiguration,
        )
    )
    unsafeWritableMountSource = true
    runner(NonContainerRunner)
    extraEnv.put(
        "IOS_MIN_VERSION",
        providers.gradleProperty("libdatachannel.ios.minVersion").orElse("15.0")
    )
}

val packageNativeForIos by tasks.registering(Jar::class) {
    group = nativeGroup
    archiveClassifier = "ios"
    if (iosPrebuiltPath == null) {
        dependsOn(compileNativeForIos)
        from(iosOutputDir) {
            include("native/lib/ios/LibDataChannelJava.xcframework/**")
            include("native/lib/ios/LibDataChannelJava.xcframework.json")
            includeEmptyDirs = false
            eachFile {
                relativePath = RelativePath.parse(true, relativePath.pathString.removePrefix("native/"))
            }
        }
    } else {
        doFirst {
            if (!iosPrebuiltPath.isDirectory) {
                throw GradleException("Prebuilt iOS path does not exist or is not a directory: $iosPrebuiltPath")
            }
            val metadata = if (iosPrebuiltPath.name.endsWith(".xcframework"))
                File(iosPrebuiltPath.parentFile, "${iosPrebuiltPath.name}.json")
            else File(iosPrebuiltPath, "LibDataChannelJava.xcframework.json")
            if (!metadata.isFile ||
                (groovy.json.JsonSlurper().parse(metadata) as? Map<*, *>)?.let { it["privateOpenSSL"] == true && it["allocator"] == "platform" && it["privateMimalloc"] != true } != true) {
                throw GradleException("Prebuilt iOS binding must embed private OpenSSL and use the platform allocator; rebuild its xcframework")
            }
        }
        if (iosPrebuiltPath.name.endsWith(".xcframework")) {
            from(iosPrebuiltPath.parentFile) {
                include("${iosPrebuiltPath.name}/**")
                include("${iosPrebuiltPath.name}.json")
                includeEmptyDirs = false
                into("lib/ios")
            }
        } else {
            from(iosPrebuiltPath) {
                include("LibDataChannelJava.xcframework/**")
                include("LibDataChannelJava.xcframework.json")
                includeEmptyDirs = false
                into("lib/ios")
            }
        }
    }
}

publishing.publications.withType<MavenPublication>().configureEach {
    artifact(packageNativeForIos)
}

packageNativeAll.configure {
    dependsOn(packageNativeForIos)
}

artifacts.add(iosConfiguration.name, packageNativeForIos)

dependencies {
    implementation("org.jmonkeyengine:native-loader:0.1.2")
    implementation("org.jmonkeyengine:native-os:0.1.2")

    annotationProcessor(libs.jniAccessGenerator)
    compileOnly(libs.jniAccessGenerator)

    testImplementation(files(packageNativeForHost))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

fun Test.configureNativeTests() {
    systemProperty("native.test.jar", packageNativeForHost.get().archiveFile.get().asFile.absolutePath)
    systemProperty("libdatachannel.native.tests", "true")
    val nativeDirectory = nativeForHostOutputDir.dir("native").asFile
    val nativeExtension = when {
        System.getProperty("os.name").lowercase().startsWith("win") -> "dll"
        System.getProperty("os.name").lowercase().contains("mac") -> "dylib"
        else -> "so"
    }
    val nativeLibrary = nativeDirectory.resolve("libdatachannel-java.$nativeExtension")
    systemProperty("libdatachannel.native.datachannel-java.path", nativeLibrary.absolutePath)
    systemProperty("native.test.library.path", nativeLibrary.absolutePath)
    systemProperty("native.test.probe.path", nativeDirectory.resolve("libdatachannel-java-test-probe.$nativeExtension").absolutePath)
    systemProperty("native.test.dependency.collision.path", nativeDirectory.resolve("libdatachannel-java-dependency-collision.$nativeExtension").absolutePath)
}

tasks.test {
    configureNativeTests()
    exclude("**/NativeAllocatorDiagnosticsTest*")
}

tasks.register<Test>("nativeAllocatorDiagnostics") {
    group = "verification"
    description = "Audit private native allocation ownership during real desktop transfers"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    configureNativeTests()
    include("**/NativeAllocatorDiagnosticsTest.class")
    val reportsDirectory = layout.buildDirectory.dir("reports/allocator-diagnostics")
    systemProperty("native.test.classpath", sourceSets.test.get().runtimeClasspath.asPath)
    systemProperty("native.test.allocator.reports", reportsDirectory.get().asFile.absolutePath)
    outputs.dir(reportsDirectory)
    doFirst {
        check(allocatorDiagnosticsEnabled.get()) {
            "Use -PnativeAllocatorDiagnostics=true to build the CI allocator instrumentation"
        }
    }
}

publishing.publications.withType<MavenPublication>().configureEach {
    if (libdatachannelGroupOverride != null) {
        groupId = libdatachannelGroupOverride
    }
    pom {
        description = "${project.description}"
    }
}

private fun Project.getSecret(name: String): Provider<String> = provider {
    val env = System.getenv(name)
        ?.ifBlank { null }
    if (env != null) {
        return@provider env
    }

    val propName = name.split("_")
        .map { it.lowercase() }
        .joinToString(separator = "") { word ->
            word.replaceFirstChar { it.uppercase() }
        }
        .replaceFirstChar { it.lowercase() }

    property(propName) as String
}

deploy {
    // dirs to upload, they will all be packaged into one bundle
    dirs = provider {
        allprojects
            .map { it.layout.buildDirectory.dir("repo").get().asFile }
            .filter { it.exists() }
            .toList()
    }
    username = project.getSecret("MAVEN_CENTRAL_PORTAL_USERNAME")
    password = project.getSecret("MAVEN_CENTRAL_PORTAL_PASSWORD")
    publishingType = if (Constants.CI) {
        PublishingType.WAIT_FOR_PUBLISHED
    } else {
        PublishingType.USER_MANAGED
    }
}

tasks.deploy {
    enabled = !releaseCandidate
    for (project in allprojects) {
        val publishTasks = project.tasks
            .withType<PublishToMavenRepository>()
        mustRunAfter(publishTasks)
    }
}

val mavenCentralDeploy by tasks.registering(DefaultTask::class) {
    group = "publishing"
    if (releaseCandidate) return@registering
    if (!isSnapshot) dependsOn(verifyReleaseSources)

    val repo = if (isSnapshot) {
        Constants.SNAPSHOTS_REPO
    } else {
        dependsOn(tasks.deploy)
        Constants.RELEASES_REPO
    }
    for (project in allprojects) {
        val publishTasks = project.tasks
            .withType<PublishToMavenRepository>()
            .matching { it.repository.name == repo }
        dependsOn(publishTasks)
    }

    doFirst {
        if (isSnapshot) {
            logger.lifecycle("Snapshot deployment!")
        } else {
            logger.lifecycle("Release deployment!")
        }
    }
}

val publishToNgeRegistry by tasks.registering(DefaultTask::class) {
    group = "publishing"
    for (project in allprojects) {
        dependsOn(project.tasks.withType<PublishToMavenRepository>().matching { it.repository.name == "ngeRegistry" })
    }
}

val publishReleaseCandidate by tasks.registering(DefaultTask::class) {
    group = "publishing"
    if (releaseCandidate) {
        dependsOn(verifyReleaseSources)
        for (project in allprojects) {
            dependsOn(project.tasks.withType<PublishToMavenRepository>()
                .matching { it.repository.name == "ngeStaging" })
        }
    }
}

val githubActions by tasks.registering(DefaultTask::class) {
    group = "publishing"
    val ref = System.getenv("GITHUB_REF")?.ifBlank { null }?.trim()
    val event = System.getenv("GITHUB_EVENT_NAME")
    val deployRelease = event == "release" && ref?.startsWith("refs/tags/") == true && !isSnapshot
    val deploySnapshot = event == "push" && ref in listOf("refs/heads/main", "refs/heads/master") &&
        System.getenv("NGE_PUBLISH_SNAPSHOTS") == "true" && isSnapshot

    if (releaseCandidate) {
        dependsOn(publishReleaseCandidate)
    } else if (deployRelease || deploySnapshot) {
        logger.lifecycle("Job in $ref will deploy!")
        dependsOn(mavenCentralDeploy)
        if (!providers.gradleProperty("ngeRegistryToken").orNull.isNullOrBlank()) {
            dependsOn(publishToNgeRegistry)
        }
    } else {
        logger.lifecycle("Job will only build!")
        dependsOn(tasks.assemble)
    }
}
