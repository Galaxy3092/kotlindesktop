import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.WriteProperties
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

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
    implementation("org.jetbrains.compose.foundation:foundation-desktop:1.9.3")
    implementation("org.jetbrains.compose.ui:ui-desktop:1.9.3")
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
val defaultVersion = "1.1.9-HOTFIX"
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
    val launcher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) }
    listOf("Msi", "Exe").forEach { format ->
        val destination = layout.buildDirectory.dir("compose/binaries/main/${format.lowercase()}")
        val installer = tasks.register<Exec>("packagePerUser$format") {
            dependsOn("createDistributable", rootProject.tasks.named("unzipWix"))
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

abstract class StageTurboDlNative : DefaultTask() {
    @get:Input abstract val archiveUrl: Property<String>
    @get:Input abstract val archiveSha256: Property<String>
    @get:Input abstract val archiveEntries: ListProperty<String>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        val output = outputDirectory.get().asFile
        output.deleteRecursively()
        output.mkdirs()
        val archive = File(temporaryDir, "turbo-dl.zip")
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = URI(archiveUrl.get()).toURL().openConnection().apply {
            connectTimeout = 20_000
            readTimeout = 120_000
        }
        connection.getInputStream().use { input ->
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
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual.equals(archiveSha256.get(), ignoreCase = true)) {
            "TurboDL archive checksum mismatch: $actual"
        }
        ZipFile(archive).use { zip ->
            archiveEntries.get().forEach { name ->
                val entry = zip.getEntry(name) ?: error("TurboDL archive is missing $name")
                zip.getInputStream(entry).use { input ->
                    File(output, File(name).name).outputStream().use { input.copyTo(it) }
                }
            }
        }
        archive.delete()
    }
}

val turboDlNativeDir = layout.buildDirectory.dir("turboDl/native")
val stageTurboDlNative = tasks.register<StageTurboDlNative>("stageTurboDlNative") {
    archiveUrl.set("https://github.com/jiayuxuan123/TurboDL/releases/download/v0.6.0/TurboDL-v0.6.0-polyglot-local.zip")
    archiveSha256.set("745096988437c81ffc4a4eb77ed247762127bb645e7c657dcccb4edc4e2b419a")
    archiveEntries.set(listOf("platforms/windows-x86_64/turbodl_engine.dll", "platforms/windows-x86_64/libcurl-x64.dll"))
    outputDirectory.set(turboDlNativeDir)
}

val stageAppResources = tasks.register<Sync>("stageAppResources") {
    from(layout.projectDirectory.dir("src/main/appResources")) {
        exclude(".gitignore", ".gitkeep")
    }
    if (isWindows) {
        from(stageTurboDlNative.flatMap { it.outputDirectory }) {
            into("common")
        }
    }
    into(stagedAppResources)
}

tasks.matching { it.name == "prepareAppResources" }.configureEach {
    dependsOn(stageAppResources)
}

