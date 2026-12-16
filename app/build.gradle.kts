@file:Suppress("UnstableApiUsage")

import com.android.build.gradle.tasks.PackageApplication
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI

plugins {
    alias(libs.plugins.agp.app)
    alias(libs.plugins.kotlin.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.lsplugin.apksign)
    alias(libs.plugins.lsplugin.resopt)
    id("kotlin-parcelize")
}

val androidCompileSdkVersion: Int = rootProject.extra["androidCompileSdkVersion"] as Int
val androidCompileNdkVersion: String = rootProject.extra["androidCompileNdkVersion"] as String
val androidBuildToolsVersion: String = rootProject.extra["androidBuildToolsVersion"] as String
val androidMinSdkVersion: Int = rootProject.extra["androidMinSdkVersion"] as Int
val androidTargetSdkVersion: Int = rootProject.extra["androidTargetSdkVersion"] as Int
val managerVersionCode: Int = rootProject.extra["managerVersionCode"] as Int
val managerVersionName: String = rootProject.extra["managerVersionName"] as String
val branchName: String = rootProject.extra["branchName"] as String
val kernelPatchVersion: String = rootProject.extra["kernelPatchVersion"] as String
// Resolve KernelPatch payloads from the maintained fork, like upstream APatch
// resolves assets from its KernelPatch release. Override with
// -PkernelPatchReleaseRepo=owner/repo when testing another compatible release.
val kernelPatchReleaseRepo: String = providers.gradleProperty("kernelPatchReleaseRepo")
    .orElse("techwithkaushik/KernelPatch").get()
val kernelPatchReleaseBaseUrl: String = "https://github.com/$kernelPatchReleaseRepo/releases/download"
// Select one Android ABI per build. Defaults to the original ARM64 behavior.
val apatchAbi: String = providers.gradleProperty("apatchAbi").orElse("arm64-v8a").get()
val apdRustTarget: String = when (apatchAbi) {
    "arm64-v8a" -> "aarch64-linux-android"
    "armeabi-v7a" -> "armv7-linux-androideabi"
    else -> error("Unsupported APatch ABI: $apatchAbi")
}

// Match upstream APatch integration: normal preBuild downloads the KernelPatch
// payloads for the selected ABI from the corresponding KernelPatch release.
// This opt-out is only for app/JNI smoke builds while ARM32 payloads are ported.
val skipKernelPatchDownloads: Boolean =
    providers.gradleProperty("apatchSkipKernelPatchDownloads").map(String::toBoolean).orElse(false).get()
// The Android userspace ABI selects executable/JNI tools. The kernel ABI
// selects kpimg independently: e.g. an ARM32 APK can patch an ARM64 kernel.
val kernelPatchAbi: String = providers.gradleProperty("kernelPatchAbi")
    .orElse("arm64-v8a").get()
require(kernelPatchAbi == "arm64-v8a" || kernelPatchAbi == "armeabi-v7a") {
    "Unsupported KernelPatch payload ABI: $kernelPatchAbi"
}
val kernelPayloadAssetSuffix: String = if (kernelPatchAbi == "armeabi-v7a") "-arm32" else ""
val userspaceToolAssetSuffix: String = if (apatchAbi == "armeabi-v7a") "-arm32" else ""
val compatKpatchVersion: String = if (apatchAbi == "armeabi-v7a") kernelPatchVersion else "0.10.7"

/*
 * Exercise all supported userspace/kernel ABI pairings without downloading
 * payloads. This is a configuration contract test, not a patch-readiness test.
 */
tasks.register("verifyAbiSelectionConfiguration") {
    doLast {
        val expectedKernelSuffix = if (kernelPatchAbi == "armeabi-v7a") "-arm32" else ""
        val expectedToolSuffix = if (apatchAbi == "armeabi-v7a") "-arm32" else ""
        check(kernelPayloadAssetSuffix == expectedKernelSuffix) {
            "Kernel payload suffix is coupled to the wrong ABI"
        }
        check(userspaceToolAssetSuffix == expectedToolSuffix) {
            "Userspace tool suffix is coupled to the wrong ABI"
        }
        check(apdRustTarget == if (apatchAbi == "armeabi-v7a") "armv7-linux-androideabi" else "aarch64-linux-android") {
            "APD target does not match Android userspace ABI"
        }
        check(kernelPatchAbi in setOf("arm64-v8a", "armeabi-v7a"))
        println("userspaceAbi=$apatchAbi")
        println("kernelPayloadAbi=$kernelPatchAbi")
        println("userspaceToolSuffix=$userspaceToolAssetSuffix")
        println("kernelPayloadSuffix=$kernelPayloadAssetSuffix")
        println("configuration=PASS (payload runtime compatibility is not implied)")
    }
}

apksign {
    storeFileProperty = "KEYSTORE_FILE"
    storePasswordProperty = "KEYSTORE_PASSWORD"
    keyAliasProperty = "KEY_ALIAS"
    keyPasswordProperty = "KEY_PASSWORD"
}

val ccache = System.getenv("PATH")?.split(File.pathSeparator)
    ?.map { File(it, "ccache") }?.firstOrNull { it.exists() }?.absolutePath

val baseFlags = listOf(
    "-Wall", "-Qunused-arguments", "-fno-rtti", "-fvisibility=hidden",
    "-fvisibility-inlines-hidden", "-fno-exceptions", "-fno-stack-protector",
    "-fomit-frame-pointer", "-Wno-builtin-macro-redefined", "-Wno-unused-value",
    "-D__FILE__=__FILE_NAME__",
    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON", "-Wno-unused", "-Wno-unused-parameter",
    "-Wno-unused-command-line-argument", "-Wno-incompatible-function-pointer-types",
    "-U_FORTIFY_SOURCE", "-D_FORTIFY_SOURCE=0"
)

val baseArgs = mutableListOf(
    "-DANDROID_STL=none", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
    "-DCMAKE_CXX_STANDARD=23", "-DCMAKE_C_STANDARD=23",
    "-DCMAKE_INTERPROCEDURAL_OPTIMIZATION=ON", "-DCMAKE_VISIBILITY_INLINES_HIDDEN=ON",
    "-DCMAKE_CXX_VISIBILITY_PRESET=hidden", "-DCMAKE_C_VISIBILITY_PRESET=hidden"
).apply { if (ccache != null) add("-DANDROID_CCACHE=$ccache") }

android {
    namespace = "me.bmax.apatch"

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            externalNativeBuild {
                cmake {
                    arguments += listOf("-DCMAKE_CXX_FLAGS_DEBUG=-Og", "-DCMAKE_C_FLAGS_DEBUG=-Og")
                }
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            multiDexEnabled = true
            vcsInfo.include = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            externalNativeBuild {
                cmake {
                    val relFlags = listOf(
                        "-flto", "-ffunction-sections", "-fdata-sections", "-Wl,--gc-sections",
                        "-fno-unwind-tables", "-fno-asynchronous-unwind-tables", "-Wl,--exclude-libs,ALL",
                        "-Ofast", "-fmerge-all-constants", "-flto=full", "-ffat-lto-objects",
                        "-fno-semantic-interposition", "-fno-threadsafe-statics"
                    )
                    cppFlags += relFlags
                    cFlags += relFlags
                    arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_CXX_FLAGS_RELEASE=-O3 -DNDEBUG", "-DCMAKE_C_FLAGS_RELEASE=-O3 -DNDEBUG")
                }
            }
        }
    }

    dependenciesInfo.includeInApk = false

    buildFeatures {
        aidl = true
        buildConfig = true
        compose = true
        prefab = true
    }

    defaultConfig {
        minSdk = androidMinSdkVersion
        targetSdk = androidTargetSdkVersion
        versionCode = managerVersionCode
        versionName = managerVersionName
        ndk.abiFilters.add(apatchAbi)
        externalNativeBuild {
            cmake {
                cppFlags += baseFlags + "-std=c++2b"
                cFlags += baseFlags + "-std=c2x"
                arguments += baseArgs
                abiFilters(apatchAbi)
            }
        }
        buildConfigField("String", "buildKPV", "\"$kernelPatchVersion\"")
        buildConfigField("boolean", "isArm32Build", if (apatchAbi == "armeabi-v7a") "true" else "false")
        base.archivesName = "APatch_${managerVersionCode}_${managerVersionName}_${branchName}"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "**"
            merges += "META-INF/com/google/android/**"
            merges += "org/commonmark/internal/util/entities.properties"
        }
    }

    externalNativeBuild {
        cmake {
            version = "3.28.0+"
            path("src/main/cpp/CMakeLists.txt")
        }
    }

    androidResources {
        generateLocaleConfig = true
    }

    compileSdk = androidCompileSdkVersion
    ndkVersion = androidCompileNdkVersion
    buildToolsVersion = androidBuildToolsVersion

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    android.sourceSets.named("main") {
        jniLibs.directories += "libs"
    }
}

// https://stackoverflow.com/a/77745844
tasks.withType<PackageApplication> {
    doFirst { appMetadata.asFile.orNull?.writeText("") }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
    }
}

fun registerDownloadTask(
    taskName: String, srcUrl: String, destPath: String, project: Project
) {
    project.tasks.register(taskName) {
        val destFile = File(destPath)

        doLast {
            if (!destFile.exists() || isFileUpdated(srcUrl, destFile)) {
                println(" - Downloading $srcUrl to ${destFile.absolutePath}")
                downloadFileRetry(srcUrl, destFile)
                println(" - Download completed.")
            } else {
                println(" - File is up-to-date, skipping download.")
            }
        }
    }
}

fun isFileUpdated(url: String, localFile: File): Boolean {
    return runCatching {
        val connection = URI.create(url).toURL().openConnection()
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.setRequestProperty("User-Agent", "APatch-Gradle-Build")
        if (connection is java.net.HttpURLConnection) {
            connection.requestMethod = "HEAD"
        }
        val remoteLastModified = connection.getHeaderFieldDate("Last-Modified", 0L)
        remoteLastModified > localFile.lastModified()
    }.getOrElse { e ->
        println(" - Update check failed for $url (${e.message}), keeping existing local file.")
        false
    }
}

fun downloadFile(url: String, destFile: File) = downloadFileRetry(url, destFile)

/** Download with connect/read timeouts and retries (robust against flaky networks). */
fun downloadFileRetry(url: String, destFile: File, maxRetries: Int = 6) {
    destFile.parentFile?.mkdirs()
    val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
    var attempt = 0
    while (true) {
        try {
            val conn = URI.create(url).toURL().openConnection()
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.setRequestProperty("User-Agent", "APatch-Gradle-Build")
            conn.getInputStream().use { input ->
                tmpFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (destFile.exists()) {
                destFile.delete()
            }
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            return
        } catch (e: Exception) {
            tmpFile.delete()
            attempt++
            if (attempt >= maxRetries) throw e
            println(" - download attempt $attempt/$maxRetries failed for $url: ${e.message}")
            Thread.sleep(2000L * attempt)
        }
    }
}

registerDownloadTask(
    taskName = "downloadKpimg",
    srcUrl = "$kernelPatchReleaseBaseUrl/$kernelPatchVersion/kpimg-android$kernelPayloadAssetSuffix",
    destPath = "${project.projectDir}/src/main/assets/kpimg",
    project = project
)

registerDownloadTask(
    taskName = "downloadKptools",
    srcUrl = "$kernelPatchReleaseBaseUrl/$kernelPatchVersion/kptools-android$userspaceToolAssetSuffix",
    destPath = "${project.projectDir}/libs/$apatchAbi/libkptools.so",
    project = project
)

// Compat kp version less than 0.10.7
// TODO: Remove in future
registerDownloadTask(
    taskName = "downloadCompatKpatch",
    srcUrl = "$kernelPatchReleaseBaseUrl/$compatKpatchVersion/kpatch-android$userspaceToolAssetSuffix",
    destPath = "${project.projectDir}/libs/$apatchAbi/libkpatch.so",
    project = project
)

// Jailbreak mode: download KernelPatch ko for every supported kernel KMI and
// package them into the APK assets so the app can load the matching one.
val jailbreakKmis = listOf(
    "android12-5.10", "android13-5.10", "android13-5.15",
    "android14-5.15", "android14-6.1", "android15-6.6", "android16-6.12", "android17-6.18",
)

tasks.register("downloadJailbreakKo") {
    doLast {
        val assetsDir = File("${project.projectDir}/src/main/assets")
        assetsDir.mkdirs()
        jailbreakKmis.forEach { kmi ->
            val srcUrl =
                "$kernelPatchReleaseBaseUrl/$kernelPatchVersion/${kmi}_kernelpatch.ko"
            val destFile = File(assetsDir, "${kmi}_kernelpatch.ko")
            if (!destFile.exists()) {
                println(" - Downloading $srcUrl to ${destFile.absolutePath}")
                downloadFileRetry(srcUrl, destFile)
            } else {
                println(" - $kmi kernelpatch.ko already present.")
            }
        }
    }
}

tasks.register<Copy>("mergeScripts") {
    into("${project.projectDir}/src/main/resources/META-INF/com/google/android")
    from(rootProject.file("${project.rootDir}/scripts/update_binary.sh")) {
        rename { "update-binary" }
    }
    from(rootProject.file("${project.rootDir}/scripts/update_script.sh")) {
        rename { "updater-script" }
    }
}

tasks.getByName("preBuild").dependsOn("mergeScripts")

// Normal builds use the same release-artifact integration as upstream APatch.
// ARM32 release assets must be published by KernelPatch before a patch-capable
// ARM32 APK can be built. Use the explicit opt-out only for app/JNI smoke tests.
if (!skipKernelPatchDownloads) {
    tasks.getByName("preBuild").dependsOn(
        "downloadKpimg",
        "downloadKptools",
        "downloadCompatKpatch",
    )
    tasks.register("verifySelectedKernelPatchPayloads") {
        dependsOn("downloadKpimg", "downloadKptools", "downloadCompatKpatch")
        doLast {
            val kpimgFile = File("${project.projectDir}/src/main/assets/kpimg")
            require(kpimgFile.isFile && kpimgFile.length() >= 64L) {
                "Missing or truncated KernelPatch payload: ${kpimgFile.absolutePath}"
            }
            val kpimg = kpimgFile.readBytes()
            require(String(kpimg, 0, 6, Charsets.US_ASCII) == "KP1158") {
                "KernelPatch preset magic is missing from kpimg"
            }
            // CONFIG_FLAG_ARM32 is bit 3; ARM64 is represented by neither
            // CONFIG_FLAG_ARM32 nor CONFIG_FLAG_X86_64 (bit 2).
            val archFlags = kpimg[16].toInt() and 0x0c
            val expectedFlags = if (kernelPatchAbi == "armeabi-v7a") 0x08 else 0x00
            require(archFlags == expectedFlags) {
                "kpimg architecture mismatch: expected $kernelPatchAbi (flags 0x${expectedFlags.toString(16)}), found 0x${archFlags.toString(16)}"
            }

            fun requireElf(file: File, abi: String) {
                require(file.isFile && file.length() >= 20L) {
                    "Missing or truncated $abi native payload: ${file.absolutePath}"
                }
                val elf = file.readBytes()
                val isArm32 = abi == "armeabi-v7a"
                val valid = elf[0] == 0x7f.toByte() &&
                    elf[1] == 'E'.code.toByte() &&
                    elf[2] == 'L'.code.toByte() &&
                    elf[3] == 'F'.code.toByte() &&
                    elf[4] == (if (isArm32) 1 else 2).toByte() &&
                    elf[5] == 1.toByte() &&
                    (elf[18].toInt() and 0xff) == (if (isArm32) 40 else 183) &&
                    elf[19] == 0.toByte()
                require(valid) {
                    "Expected a little-endian ${if (isArm32) "ELF32 ARM" else "ELF64 AArch64"} payload: ${file.absolutePath}"
                }
            }

            val nativeDir = File("${project.projectDir}/libs/$apatchAbi")
            // bootctl is only required for inactive-slot installation. Normal
            // patching must remain buildable on devices without a boot-control HAL.
            listOf("libkptools.so", "libkpatch.so", "libbusybox.so")
                .forEach { requireElf(File(nativeDir, it), apatchAbi) }
            File(nativeDir, "libbootctl.so").takeIf { it.isFile }
                ?.let { requireElf(it, apatchAbi) }
        }
    }
    tasks.getByName("preBuild").dependsOn("verifySelectedKernelPatchPayloads")
    // KernelPatch currently publishes Jailbreak KOs for ARM64 only.
    if (kernelPatchAbi == "arm64-v8a") {
        tasks.getByName("preBuild").dependsOn("downloadJailbreakKo")
    }
}

// https://github.com/bbqsrc/cargo-ndk
// cargo ndk -t arm64-v8a build --release
tasks.register<Exec>("cargoBuild") {
    executable("cargo")
    // APatch minSdk is 26. cargo-ndk otherwise defaults to API 21 for
    // armeabi-v7a, where bionic does not declare fseeko/ftello used by
    // vendored Lua's LUA_USE_LINUX implementation.
    val ndkArgs = mutableListOf("ndk", "-t", apatchAbi)
    if (apatchAbi == "armeabi-v7a") {
        ndkArgs.addAll(listOf("--platform", "26"))
    }
    ndkArgs.addAll(listOf("build", "--release"))
    args(*ndkArgs.toTypedArray())
    workingDir("${project.rootDir}/apd")
}

tasks.register<Copy>("buildApd") {
    dependsOn("cargoBuild")
    from("${project.rootDir}/apd/target/$apdRustTarget/release/apd")
    into("${project.projectDir}/libs/$apatchAbi")
    rename("apd", "libapd.so")
}

tasks.configureEach {
    if (name == "mergeDebugJniLibFolders" || name == "mergeReleaseJniLibFolders") {
        dependsOn("buildApd")
    }
}

tasks.register<Exec>("cargoClean") {
    executable("cargo")
    args("clean")
    workingDir("${project.rootDir}/apd")
}

tasks.register<Delete>("apdClean") {
    dependsOn("cargoClean")
    delete(file("${project.projectDir}/libs/$apatchAbi/libapd.so"))
}

tasks.clean {
    dependsOn("apdClean")
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.webkit)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.runtime.livedata)

    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(libs.androidx.navigation.compose)
    implementation(libs.miuix.ui)
    implementation(libs.miuix.blur)
    implementation(libs.miuix.icons)
    implementation(libs.miuix.preference)
    implementation(libs.commons.compress)
    implementation(libs.xz)

    implementation(libs.com.github.topjohnwu.libsu.core)
    implementation(libs.com.github.topjohnwu.libsu.service)
    implementation(libs.com.github.topjohnwu.libsu.nio)
    implementation(libs.com.github.topjohnwu.libsu.io)

    implementation(libs.dev.rikka.rikkax.parcelablelist)

    implementation(libs.io.coil.kt.coil3.coil.compose)
    implementation(libs.appiconloader)

    implementation(libs.kotlinx.coroutines.core)

    implementation(libs.okhttp)

    implementation(libs.markdown)

    implementation(libs.ini4j)

    compileOnly(libs.cxx)
}
