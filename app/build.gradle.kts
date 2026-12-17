import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.WriteProperties
import org.gradle.process.ExecOperations
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLClassLoader
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.inject.Inject

plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21"
}

repositories {
    mavenLocal()
    maven { url = uri(rootProject.layout.projectDirectory.dir("libs/turbodl-repo")) }
    mavenCentral()
    google()
    gradlePluginPortal()
    maven("https://repo.bitsquidd.xyz/repository/bit/")
}

kotlin {
    jvmToolchain(21)
}

val osName = System.getProperty("os.name").lowercase()
val isWindows = osName.startsWith("windows")
val isLinux = osName.startsWith("linux")
val wasmtimeClassifier = when {
    isWindows -> "windows-x86_64"
    isLinux -> "linux-x86_64"
    else -> error("Unsupported OS: $osName")
}
val wasmtimeVersion = "48.0.0-2.0.0"

val wasmtimeJniSlim = tasks.register<Jar>("wasmtimeJniSlim") {
    archiveBaseName.set("wasmtime4j-jni-slim")
    destinationDirectory.set(layout.buildDirectory.dir("slimJars"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    val full = configurations.detachedConfiguration(
        dependencies.create("ai.tegmentum:wasmtime4j-jni:$wasmtimeVersion")
    ).apply { isTransitive = false }
    from({ zipTree(full.singleFile) }) {
        exclude("natives/**", "META-INF/MANIFEST.MF")
    }
}

configurations.configureEach {
    exclude(group = "ai.tegmentum", module = "wasmtime4j-jni")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":mpv"))
    implementation(compose.desktop.currentOs)
    implementation(compose.materialIconsExtended)
    implementation("net.java.dev.jna:jna:5.14.0")
    implementation("net.java.dev.jna:jna-platform:5.14.0")
    implementation("xyz.orbitary:perigee:0.0.2")
    implementation("org.jetbrains.compose.material3:material3-desktop:1.9.0")
    implementation("io.github.kashif-mehmood-km:backdrop:0.0.1-alpha02")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    implementation("io.coil-kt.coil3:coil-svg:3.3.0")
    implementation("io.github.oshai:kotlin-logging-jvm:5.1.4")
    implementation("ch.qos.logback:logback-classic:1.4.14")
    implementation(kotlin("stdlib"))
    implementation("dev.turbodl:turbodl-core:0.6.0")
    implementation("dev.turbodl:turbo-plugin-bootstrap:0.6.0")
    implementation("dev.turbodl:turbo-plugin-hls:0.6.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("net.sf.sevenzipjbinding:sevenzipjbinding:26.06-2.3")
    if (isWindows) {
        runtimeOnly("net.sf.sevenzipjbinding:sevenzipjbinding-windows-amd64:26.06-2.3")
    }
    implementation("ai.tegmentum:wasmtime4j:$wasmtimeVersion")
    // was a transitive dependency of wasmtime4j-jni, which is now excluded above
    implementation("ai.tegmentum:wasmtime4j-native-loader:$wasmtimeVersion")
    implementation(files(wasmtimeJniSlim.flatMap { it.archiveFile }))
    implementation("ai.tegmentum:wasmtime4j-native:$wasmtimeVersion:$wasmtimeClassifier")
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
}

// Overridable from CI: -PappVersion=1.2.3-HOTFIX -Pportable=true
val defaultVersion = "1.2.0-RELEASE"
val appVersion = providers.gradleProperty("appVersion").orNull ?: defaultVersion
// App version may carry a release suffix (e.g. 1.1.1-HOTFIX), but jpackage/MSI
// only accept a plain numeric MAJOR.MINOR.PATCH.
val versionPattern = Regex("""^[0-9]+\.[0-9]+\.[0-9]+(?:-(HOTFIX|RELEASE|PRE|TESTING))?$""")
require(versionPattern.matches(appVersion)) {
    "Invalid appVersion '$appVersion'. Expected MAJOR.MINOR.PATCH optionally followed by " +
        "-HOTFIX, -RELEASE, -PRE or -TESTING (e.g. 1.2.3-HOTFIX or 1.2.3). " +
        "Pass it as -PappVersion=<version>."
}
val numericPackageVersion = appVersion.substringBefore('-')
require(Regex("""^[0-9]+\.[0-9]+\.[0-9]+$""").matches(numericPackageVersion)) {
    "Invalid numeric package version '$numericPackageVersion' derived from appVersion '$appVersion'. " +
        "MSI/EXE packaging requires MAJOR.MINOR.PATCH with digits only, e.g. 1.1.1."
}
val portableBuild = providers.gradleProperty("portable").orNull == "true"
val windowsInstallDir = if (portableBuild) "AniLifePortableApp" else "AniLifeApp"
val windowsUpgradeUuid = if (portableBuild) "b2c3d4e5-f6a7-4890-8bcd-ef0123456789" else "a1b2c3d4-e5f6-4789-9abc-def012345678"
val generatedVersionResources = layout.buildDirectory.dir("generated/versionResources")
val stagedAppResources = layout.buildDirectory.dir("appResources")

val generateVersionProperties = tasks.register<WriteProperties>("generateVersionProperties") {
    destinationFile.set(generatedVersionResources.get().file("version/version.properties"))
    property("version", appVersion)
}

sourceSets.main {
    resources.srcDir(generatedVersionResources)
}

tasks.processResources {
    dependsOn(generateVersionProperties)
    exclude("upscaler/**", "ffmpeg/**", "mpv/**", "jre/**")
}

compose.desktop {
    application {
        mainClass = "me.enivzoy.anilife.app.MainKt"
        jvmArgs += "-XX:+HeapDumpOnOutOfMemoryError"
        nativeDistributions {
            if (isLinux) {
                targetFormats(TargetFormat.Deb)
            } else {
                targetFormats(TargetFormat.Exe, TargetFormat.Msi)
            }
            packageName = "AniLife"
            packageVersion = numericPackageVersion
            vendor = "github.com/anilifecommunity"
            appResourcesRootDir.set(stagedAppResources)
            includeAllModules = false
            modules(
                "java.base",
                "java.desktop",
                "java.instrument",
                "java.logging",
                "java.management",
                "java.net.http",
                "java.naming",
                "java.security.jgss",
                "java.sql",
                "java.xml",
                "jdk.httpserver",
                "jdk.compiler",
                "jdk.unsupported",
            )
            linux {
                packageName = "anilife"
                shortcut = true
                iconFile.set(file("src/main/resources/anilife-256.png"))
            }
            windows {
                menu = !portableBuild
                shortcut = !portableBuild
                perUserInstall = true
                installationPath = windowsInstallDir
                dirChooser = true
                iconFile.set(file("src/main/resources/anilife.ico"))
                upgradeUuid = windowsUpgradeUuid
            }
        }
    }
}

// Compose clears jpackage's resource directory, so package the app image directly to apply our WiX overrides.
if (isWindows) {
    val windowsResources = layout.projectDirectory.dir("src/main/appResources/windows")
    val appImage = layout.buildDirectory.dir("compose/binaries/main/app/AniLife")
    val installerIcon = layout.projectDirectory.file("src/main/resources/anilife.ico")
    val wixDirectory = rootProject.layout.buildDirectory.dir("wix311")
    val signScript = rootProject.layout.projectDirectory.file("scripts/Sign-WindowsBinaries.ps1")
    val requireSigning = providers.gradleProperty("requireSigning").orNull == "true"
    val launcher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) }
    val runtimeJars = files(configurations.runtimeClasspath)
    val stageAppImageNatives = tasks.register("stageAppImageNatives") {
        dependsOn("createDistributable")
        inputs.files(runtimeJars)
        inputs.dir(appImage)
        outputs.upToDateWhen { false }
        doLast {
            val appDir = appImage.get().dir("app").asFile
            if (!appDir.isDirectory) return@doLast
            val wantedSuffixes = listOf(
                "com/sun/jna/win32-x86-64/jnidispatch.dll",
                "natives/windows-x86_64/wasmtime4j.dll",
            )
            runtimeJars.files
                .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
                .forEach { jarFile ->
                    ZipFile(jarFile).use { zip ->
                        zip.entries().asSequence().forEach { entry ->
                            if (entry.isDirectory) return@forEach
                            val normalized = entry.name.replace('\\', '/')
                            if (wantedSuffixes.any { normalized.equals(it, ignoreCase = true) }) {
                                val target = File(appDir, File(normalized).name)
                                zip.getInputStream(entry).use { input ->
                                    target.outputStream().use { input.copyTo(it) }
                                }
                            }
                        }
                    }
                }
        }
    }
    val signAppImage = tasks.register<Exec>("signAppImage") {
        dependsOn(stageAppImageNatives)
        inputs.dir(appImage)
        inputs.file(signScript)
        outputs.upToDateWhen { false }
        executable("powershell.exe")
        val argsList = mutableListOf(
            "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
            "-File", signScript.asFile.absolutePath,
            "-Paths",
            appImage.get().file("AniLife.exe").asFile.absolutePath,
            appImage.get().dir("app").asFile.absolutePath,
        )
        if (requireSigning) argsList.add("-RequireSigning")
        args(argsList)
    }
    tasks.matching { it.name == "createDistributable" }.configureEach {
        finalizedBy(signAppImage)
    }
    listOf("Msi", "Exe").forEach { format ->
        val destination = layout.buildDirectory.dir("compose/binaries/main/${format.lowercase()}")
        val installer = tasks.register<Exec>("packagePerUser$format") {
            dependsOn(signAppImage, rootProject.tasks.named("unzipWix"))
            inputs.dir(windowsResources)
            inputs.dir(appImage)
            inputs.file(installerIcon)
            inputs.property("version", numericPackageVersion)
            inputs.property("portable", portableBuild)
            outputs.dir(destination)
            val jpackage = launcher.map { it.metadata.installationPath.file("bin/jpackage.exe").asFile }
            executable(jpackage.get())
            environment("PATH", "${wixDirectory.get().asFile.absolutePath};${System.getenv("PATH")}")
            environment("ANILIFE_INSTALLER_PATCH", windowsResources.file("remove-recursive-cleaner.ps1").asFile.absolutePath)
            args("--type", format.lowercase(), "--app-image", appImage.get().asFile.absolutePath,
                "--resource-dir", windowsResources.asFile.absolutePath,
                "--icon", installerIcon.asFile.absolutePath,
                "--dest", destination.get().asFile.absolutePath,
                "--name", "AniLife", "--app-version", numericPackageVersion,
                "--vendor", "github.com/anilifecommunity", "--win-per-user-install",
                "--install-dir", windowsInstallDir, "--win-upgrade-uuid", windowsUpgradeUuid,
                "--win-dir-chooser")
            if (!portableBuild) args("--win-shortcut", "--win-menu", "--win-shortcut-prompt")
            doFirst { destination.get().asFile.mkdirs() }
            if (format == "Msi") {
                val msi = destination.get().file("AniLife-$numericPackageVersion.msi").asFile
                val patch = windowsResources.file("remove-recursive-cleaner.ps1").asFile
                doLast {
                    val process = ProcessBuilder(
                        "powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                        "-File", patch.absolutePath, msi.absolutePath,
                    ).inheritIO().start()
                    check(process.waitFor() == 0) { "Failed to remove jpackage's recursive uninstall cleaner" }
                }
            }
        }
        tasks.matching { it.name == "package$format" }.configureEach {
            dependsOn(installer)
            onlyIf("The per-user installer task packages the Compose app image") { false }
        }
    }
}

tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask>().configureEach {
    val level = Class.forName("org.jetbrains.compose.desktop.application.internal.RuntimeCompressionLevel")
        .getField("ZIP").get(null)
    @Suppress("UNCHECKED_CAST")
    (javaClass.getMethod("getCompressionLevel\$compose").invoke(this)
        as org.gradle.api.provider.Property<Any>).set(level)
}

tasks.test {
    useJUnitPlatform()
}

fun downloadAndVerifyArchive(url: String, archive: File, expectedSha256: String) {
    val digest = MessageDigest.getInstance("SHA-256")
    val connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = true
        connectTimeout = 20_000
        readTimeout = 180_000
        setRequestProperty("User-Agent", "AniLife-Build/1.0")
        setRequestProperty("Accept", "application/octet-stream")
    }
    try {
        val status = connection.responseCode
        check(status in 200..299) { "Download failed ($status) for $url" }
        connection.inputStream.use { input ->
            archive.outputStream().use { target ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    target.write(buffer, 0, read)
                }
            }
        }
    } finally {
        connection.disconnect()
    }
    val actual = digest.digest().joinToString("") { "%02x".format(it) }
    check(actual.equals(expectedSha256, ignoreCase = true)) {
        "Archive checksum mismatch for $url: expected $expectedSha256, got $actual"
    }
}

fun fetchTextWithUserAgent(url: String): String {
    val connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = true
        connectTimeout = 20_000
        readTimeout = 60_000
        setRequestProperty("User-Agent", "AniLife-Build/1.0")
    }
    return try {
        val status = connection.responseCode
        check(status in 200..299) { "Metadata fetch failed ($status) for $url" }
        connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    } finally {
        connection.disconnect()
    }
}

abstract class StageZipNative : DefaultTask() {
    @get:Input abstract val archiveUrl: Property<String>
    @get:Input abstract val archiveSha256: Property<String>
    @get:Input @get:Optional abstract val archiveEntries: ListProperty<String>
    @get:Input @get:Optional abstract val archivePrefixes: ListProperty<String>
    @get:Input abstract val flattenEntries: Property<Boolean>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        val output = outputDirectory.get().asFile
        output.deleteRecursively()
        output.mkdirs()
        val archive = File(temporaryDir, "archive.zip")
        try {
            downloadAndVerifyArchive(archiveUrl.get(), archive, archiveSha256.get())
            val exactEntries = archiveEntries.orNull.orEmpty().toSet()
            val prefixes = archivePrefixes.orNull.orEmpty()
            val flatten = flattenEntries.get()
            ZipFile(archive).use { zip ->
                val matched = mutableSetOf<String>()
                zip.entries().asSequence().forEach { entry ->
                    if (entry.isDirectory) return@forEach
                    val name = entry.name.replace('\\', '/')
                    val keep = (exactEntries.isNotEmpty() && name in exactEntries) ||
                        prefixes.any { prefix -> name.startsWith(prefix) }
                    if (!keep) return@forEach
                    matched += name
                    val destFile = if (flatten) {
                        File(output, File(name).name)
                    } else {
                        File(output, name).also { it.parentFile?.mkdirs() }
                    }
                    check(destFile.toPath().toAbsolutePath().normalize().startsWith(output.toPath().toAbsolutePath().normalize())) {
                        "Unsafe zip entry path: $name"
                    }
                    zip.getInputStream(entry).use { input ->
                        destFile.outputStream().use { input.copyTo(it) }
                    }
                }
                exactEntries.forEach { expected ->
                    check(expected in matched) { "Archive ${archiveUrl.get()} is missing $expected" }
                }
            }
        } finally {
            archive.delete()
        }
    }
}

abstract class StageFfmpegNative : DefaultTask() {
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    init {
        outputs.upToDateWhen {
            val out = outputDirectory.get().asFile
            File(out, "ffmpeg.exe").isFile && File(out, "ffprobe.exe").isFile
        }
    }

    @TaskAction
    fun stage() {
        val output = outputDirectory.get().asFile
        output.deleteRecursively()
        output.mkdirs()
        val (url, sha256) = resolveFfmpegSource()
        val archive = File(temporaryDir, "ffmpeg.zip")
        try {
            downloadAndVerifyArchive(url, archive, sha256)
            val wanted = setOf("ffmpeg.exe", "ffprobe.exe")
            val extracted = mutableSetOf<String>()
            ZipFile(archive).use { zip ->
                zip.entries().asSequence().forEach { entry ->
                    if (entry.isDirectory) return@forEach
                    val name = entry.name.replace('\\', '/')
                    val fileName = name.substringAfterLast('/')
                    if (!name.contains("/bin/") || fileName !in wanted) return@forEach
                    zip.getInputStream(entry).use { input ->
                        File(output, fileName).outputStream().use { input.copyTo(it) }
                    }
                    extracted += fileName
                }
            }
            check(extracted == wanted) { "FFmpeg archive $url did not contain both ffmpeg.exe and ffprobe.exe" }
        } finally {
            archive.delete()
        }
    }

    private fun resolveFfmpegSource(): Pair<String, String> {
        val shaRegex = Regex("^[0-9a-fA-F]{64}$")
        val btbnAsset = "ffmpeg-master-latest-win64-gpl.zip"
        runCatching {
            val checksums = fetchTextWithUserAgent(
                "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/checksums.sha256",
            )
            val match = checksums.lineSequence()
                .map { it.trim() }
                .firstOrNull { line ->
                    val parts = line.split(Regex("\\s+"))
                    parts.size >= 2 && parts.last().removePrefix("*") == btbnAsset && shaRegex.matches(parts.first())
                }
            if (match != null) {
                return "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/$btbnAsset" to
                    match.substringBefore(' ').trim().lowercase()
            }
        }
        val gyanUrl = "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip"
        val gyanHashText = fetchTextWithUserAgent("$gyanUrl.sha256")
        val gyanHash = Regex("[0-9a-fA-F]{64}").find(gyanHashText)?.value?.lowercase()
            ?: error("Could not resolve FFmpeg SHA-256 from BtbN or gyan.dev")
        return gyanUrl to gyanHash
    }
}

abstract class StageMpvNative : DefaultTask() {
    @get:Input abstract val archiveUrl: Property<String>
    @get:Input abstract val archiveSha256: Property<String>
    @get:InputFiles abstract val sevenZipClasspath: ConfigurableFileCollection
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction
    fun stage() {
        val output = outputDirectory.get().asFile
        output.deleteRecursively()
        output.mkdirs()
        val archive = File(temporaryDir, "mpv-dev.7z")
        try {
            downloadAndVerifyArchive(archiveUrl.get(), archive, archiveSha256.get())
            val sevenZipExe = listOfNotNull(
                File("C:\\Program Files\\7-Zip\\7z.exe").takeIf(File::isFile)?.absolutePath,
                File("C:\\Program Files (x86)\\7-Zip\\7z.exe").takeIf(File::isFile)?.absolutePath,
                "7z.exe".takeIf {
                    runCatching {
                        execOperations.exec { commandLine("where.exe", "7z.exe"); isIgnoreExitValue = true }.exitValue == 0
                    }.getOrDefault(false)
                },
            ).firstOrNull()
            if (sevenZipExe != null) {
                execOperations.exec {
                    commandLine(sevenZipExe, "e", "-y", "-o${output.absolutePath}", archive.absolutePath, "libmpv-2.dll")
                }
            } else {
                extractWithSevenZipJBinding(archive, output)
            }
            check(File(output, "libmpv-2.dll").isFile) { "mpv archive did not produce libmpv-2.dll" }
        } finally {
            archive.delete()
        }
    }

    private fun extractWithSevenZipJBinding(archive: File, output: File) {
        val urls = sevenZipClasspath.files.map { it.toURI().toURL() }.toTypedArray()
        URLClassLoader(urls, javaClass.classLoader).use { loader ->
            val sevenZipClass = loader.loadClass("net.sf.sevenzipjbinding.SevenZip")
            val rafInStreamClass = loader.loadClass("net.sf.sevenzipjbinding.impl.RandomAccessFileInStream")
            val sequentialOutStreamClass = loader.loadClass("net.sf.sevenzipjbinding.ISequentialOutStream")
            sevenZipClass.getMethod("initSevenZipFromPlatformJAR").invoke(null)
            RandomAccessFile(archive, "r").use { raf ->
                val inStream = rafInStreamClass.getConstructor(RandomAccessFile::class.java).newInstance(raf)
                val inArchive = sevenZipClass
                    .getMethod("openInArchive", loader.loadClass("net.sf.sevenzipjbinding.ArchiveFormat"), loader.loadClass("net.sf.sevenzipjbinding.IInStream"))
                    .invoke(null, null, inStream)
                try {
                    val simple = inArchive.javaClass.getMethod("getSimpleInterface").invoke(inArchive)
                    val items = simple.javaClass.getMethod("getArchiveItems").invoke(simple) as Array<*>
                    val targetItem = items.firstOrNull { item ->
                        item != null &&
                            !(item.javaClass.getMethod("isFolder").invoke(item) as Boolean) &&
                            (item.javaClass.getMethod("getPath").invoke(item) as? String)
                                ?.replace('\\', '/')?.substringAfterLast('/')
                                .equals("libmpv-2.dll", ignoreCase = true)
                    } ?: error("mpv archive is missing libmpv-2.dll")
                    File(output, "libmpv-2.dll").outputStream().use { out ->
                        val proxy = Proxy.newProxyInstance(
                            loader,
                            arrayOf(sequentialOutStreamClass),
                        ) { _: Any?, method: Method, args: Array<Any?>? ->
                            if (method.name == "write" && args != null) {
                                val bytes = args[0] as ByteArray
                                out.write(bytes)
                                bytes.size
                            } else {
                                null
                            }
                        }
                        val result = targetItem.javaClass
                            .getMethod("extractSlow", sequentialOutStreamClass)
                            .invoke(targetItem, proxy)
                        check(result.toString() == "OK") { "Failed to extract libmpv-2.dll: $result" }
                    }
                } finally {
                    inArchive.javaClass.getMethod("close").invoke(inArchive)
                }
            }
        }
    }
}

val turboDlNativeDir = layout.buildDirectory.dir("stagedNatives/turboDl")
val stageTurboDlNative = tasks.register<StageZipNative>("stageTurboDlNative") {
    archiveUrl.set("https://github.com/jiayuxuan123/TurboDL/releases/download/v0.6.0/TurboDL-v0.6.0-polyglot-local.zip")
    archiveSha256.set("745096988437c81ffc4a4eb77ed247762127bb645e7c657dcccb4edc4e2b419a")
    archiveEntries.set(
        listOf(
            "platforms/windows-x86_64/turbodl_engine.dll",
            "platforms/windows-x86_64/libcurl-x64.dll",
            "platforms/windows-x86_64/libtorrent-rasterbar.dll",
            "platforms/windows-x86_64/avformat-63.dll",
            "platforms/windows-x86_64/avcodec-63.dll",
            "platforms/windows-x86_64/avutil-61.dll",
        ),
    )
    flattenEntries.set(true)
    outputDirectory.set(turboDlNativeDir)
}

val mpvNativeDir = layout.buildDirectory.dir("stagedNatives/mpv")
val stageMpvNative = tasks.register<StageMpvNative>("stageMpvNative") {
    archiveUrl.set("https://github.com/shinchiro/mpv-winbuild-cmake/releases/download/20261111/mpv-dev-x86_64-20261111-git-bcde6b93cc.7z")
    archiveSha256.set("273c079b11ea5575822f972756f4c9a71149a5c10130353abeb8586738938452")
    if (isWindows) {
        sevenZipClasspath.from(
            configurations.detachedConfiguration(
                dependencies.create("net.sf.sevenzipjbinding:sevenzipjbinding:26.06-2.3"),
                dependencies.create("net.sf.sevenzipjbinding:sevenzipjbinding-windows-amd64:26.06-2.3"),
            ),
        )
    }
    outputDirectory.set(mpvNativeDir)
}

val vulkanNativeDir = layout.buildDirectory.dir("stagedNatives/vulkan")
val stageVulkanNative = tasks.register<StageZipNative>("stageVulkanNative") {
    archiveUrl.set("https://sdk.lunarg.com/sdk/download/1.4.370.0/windows/VulkanRT-X64-1.4.370.0-Components.zip")
    archiveSha256.set("c6da9e9a9cd77302e93fa4d1c5e1bbe7587abad80108d5dbebebe0d9ee9dd82f")
    archiveEntries.set(listOf("VulkanRT-X64-1.4.370.0-Components/x64/vulkan-1.dll"))
    flattenEntries.set(true)
    outputDirectory.set(vulkanNativeDir)
}

val ffmpegNativeDir = layout.buildDirectory.dir("stagedNatives/ffmpeg")
val stageFfmpegNative = tasks.register<StageFfmpegNative>("stageFfmpegNative") {
    outputDirectory.set(ffmpegNativeDir)
}

val upscalerNativeDir = layout.buildDirectory.dir("stagedNatives/upscaler")
val stageUpscalerNative = tasks.register<StageZipNative>("stageUpscalerNative") {
    archiveUrl.set("https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesrgan-ncnn-vulkan-20220424-windows.zip")
    archiveSha256.set("abc02804e17982a3be33675e4d471e91ea374e65b70167abc09e31acb412802d")
    archiveEntries.set(listOf("realesrgan-ncnn-vulkan.exe", "vcomp140.dll"))
    archivePrefixes.set(listOf("models/"))
    flattenEntries.set(false)
    outputDirectory.set(upscalerNativeDir)
}

val stageAppResources = tasks.register<Sync>("stageAppResources") {
    from(layout.projectDirectory.dir("src/main/appResources")) {
        exclude(".gitignore", ".gitkeep")
    }
    if (isWindows) {
        from(stageTurboDlNative.flatMap { it.outputDirectory }) {
            into("common")
        }
        from(stageMpvNative.flatMap { it.outputDirectory }) {
            into("common/mpv")
        }
        from(stageVulkanNative.flatMap { it.outputDirectory }) {
            into("common/vulkan")
        }
        from(stageFfmpegNative.flatMap { it.outputDirectory }) {
            into("common/ffmpeg")
        }
        from(stageUpscalerNative.flatMap { it.outputDirectory }) {
            into("common/upscaler")
        }
    }
    into(stagedAppResources)
}

tasks.matching { it.name == "prepareAppResources" }.configureEach {
    dependsOn(stageAppResources)
}

