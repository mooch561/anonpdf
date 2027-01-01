import java.net.URI
import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Properties

// AGP 9 compiles Kotlin itself, so there is no separate Kotlin Gradle plugin —
// only the Compose compiler plugin, which is still applied explicitly.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing is opt-in: drop a keystore.properties in the repo root (it is
// gitignored) and the release build gets signed. Without it the build still
// works, it just produces an unsigned release artifact.
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
val hasReleaseSigning = keystoreProps.getProperty("storeFile") != null

android {
    namespace = "io.github.fanfeast.anonpdf"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.fanfeast.anonpdf"
        minSdk = 31
        targetSdk = 37
        versionCode = 5
        versionName = "1.5.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                // v1 (JAR) signing only matters below API 24 and minSdk is 31.
                // v3 adds key-rotation support for direct APK installs.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    // The translation files are packed into the APK, so the app needs no setup.
    sourceSets.getByName("main").assets.srcDir("translate-assets")
    androidResources { noCompress += listOf("onnx", "traineddata", "spm", "data", "SRC") }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // The About screen shows the version name.
        buildConfig = true
    }

    // The PDF engine lives in shared-engine/ so the desktop app can compile the
    // same source (see desktop-engine/). This module still builds it directly.
    sourceSets {
        getByName("main").kotlin.srcDir("../shared-engine/src/main/kotlin")
        // The screens shared with the desktop app, likewise.
        getByName("main").kotlin.srcDir("../shared-ui/src/main/kotlin")
        getByName("test").kotlin.srcDir("../shared-ui/src/test/kotlin")
        getByName("test").kotlin.srcDir("../shared-engine/src/test/kotlin")
        // Engine tests that need a real renderer run on a device here.
        getByName("androidTest").kotlin.srcDir("../shared-engine/src/deviceTest/kotlin")
        // CI's English language pack for the OCR test, as a test asset; never in the app.
        System.getenv("ANONPDF_TESSDATA")?.let { getByName("androidTest").assets.srcDir(it) }
    }

    packaging {
        // Compressed in the APK and unpacked at install, rather than stored as-is:
        // the recogniser's libraries are most of the app's size, and this roughly
        // halves the download for the APK on the releases page.
        jniLibs { useLegacyPackaging = true }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                // GraalVM native-image hints in the JavaCPP jars; nothing reads them on Android.
                "META-INF/native-image/**",
                // C headers and build files the image library's jars carry beside
                // its libraries, for compiling against it. Play rejects them in a bundle.
                "lib/*/include/**",
                "lib/*/lib/**",
                // Tesseract's command-line program; the app calls the library.
                "lib/*/tesseract",
            )
        }
    }
}

// Downloads the model and OCR pack once, while building. The app itself stays offline.
val fetchTranslateAssets by tasks.registering {
    val root = layout.projectDirectory.dir("translate-assets").asFile
    doLast {
        val model = "https://huggingface.co/Xenova/opus-mt-zh-en/resolve/main"
        // Ask which files each repository has, as the weights may sit beside the .onnx files.
        val indicFiles = listOf("tamil" to "en-indic", "hindi" to "indic-en").flatMap { (folder, way) ->
            val repo = "hari31416/indictrans2-$way-dist-200M-ONNX-int8"
            val listing = URI("https://huggingface.co/api/models/$repo/tree/main").toURL().readText()
            Regex("\"path\":\"([^\"/]+)\"").findAll(listing).map { it.groupValues[1] }.filter {
                (it.endsWith(".onnx") || it.endsWith(".data") || it == "model.SRC" || it.startsWith("dict.")) &&
                    !it.startsWith("decoder_with_past")
            }.map { "$folder/$it" to "https://huggingface.co/$repo/resolve/main/$it" }.toList()
        }.toMap()
        (indicFiles + mapOf(
            "tessdata/hin.traineddata" to
                "https://raw.githubusercontent.com/tesseract-ocr/tessdata_best/main/hin.traineddata",
            "tessdata/eng.traineddata" to
                "https://raw.githubusercontent.com/tesseract-ocr/tessdata_best/main/eng.traineddata",
            "translate/encoder_model_quantized.onnx" to "$model/onnx/encoder_model_quantized.onnx",
            "translate/decoder_model_quantized.onnx" to "$model/onnx/decoder_model_quantized.onnx",
            "translate/source.spm" to "$model/source.spm",
            "translate/vocab.json" to "$model/vocab.json",
            "tessdata/chi_tra.traineddata" to
                "https://raw.githubusercontent.com/tesseract-ocr/tessdata_best/main/chi_tra.traineddata",
        )).forEach { (path, url) ->
            val target = File(root, path)
            if (target.length() > 0) return@forEach
            target.parentFile.mkdirs()
            logger.lifecycle("Downloading ${target.name}")
            val part = File(target.path + ".part")
            URI(url).toURL().openStream().use { input -> part.outputStream().use { input.copyTo(it) } }
            check(part.renameTo(target)) { "Could not save ${target.name}" }
        }
    }
}
tasks.named("preBuild") { dependsOn(fetchTranslateAssets) }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.documentfile)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // BouncyCastle comes along with PDFBox but is only reachable from its
    // certificate-based ("public key") encryption handler, which AnonPDF does not
    // expose. Password protection uses AES via the platform's own JCE. Dropping it
    // removes ~4 MB of unused code — most of it post-quantum algorithms — and the
    // protect/unlock instrumented tests prove the remaining paths still work.
    implementation(libs.pdfbox.android) {
        exclude(group = "org.bouncycastle")
    }

    // Text recognition: Tesseract, run in-process from the native library inside
    // the app. 64-bit only, as JavaCPP no longer builds 32-bit ARM: on a 32-bit
    // phone the app installs and works as before, and says OCR isn't available.
    implementation(libs.tesseract)
    // On-device Chinese to English translation.
    implementation(libs.onnxruntime)
    listOf("android-arm64", "android-x86_64").forEach { platform ->
        listOf(libs.javacpp, libs.leptonica, libs.tesseract).forEach { lib ->
            implementation(variantOf(lib) { classifier(platform) })
        }
    }

    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}

// >>> exportApk (managed by the export-apk skill) >>>
// ./gradlew exportApk : builds the APK and copies it to the Downloads folder.
//   Termux (Android):  the phone's Download folder (run `termux-setup-storage` once)
//   WSL (Windows):     the Windows Downloads folder through the /mnt/c mount
//   Native Windows:    %USERPROFILE%\Downloads
// Options (gradle.properties, or -P on the command line):
//   EXPORT_APK_DIR=/some/folder   use this folder instead of auto-detecting
//   exportVariant=release         export the release APK instead of the debug one
fun detectExportDir(): File? {
    val os = System.getProperty("os.name").lowercase()
    val env = System.getenv()

    // Native Windows (PowerShell / cmd)
    if (os.contains("windows")) {
        println("exportApk: detected Windows")
        return File(System.getProperty("user.home"), "Downloads")
    }

    // Termux on Android
    val isTermux = env["TERMUX_VERSION"] != null ||
        (env["PREFIX"] ?: "").contains("com.termux") ||
        File("/data/data/com.termux").exists()
    if (isTermux) {
        println("exportApk: detected Termux")
        val home = env["HOME"] ?: System.getProperty("user.home")
        return listOf(
            File(home, "storage/downloads"),
            File("/storage/emulated/0/Download"),
            File("/sdcard/Download")
        ).firstOrNull { it.isDirectory }
    }

    // WSL: Windows Downloads through the /mnt/c mount
    val isWsl = env["WSL_DISTRO_NAME"] != null ||
        File("/proc/sys/fs/binfmt_misc/WSLInterop").exists()
    if (isWsl) {
        println("exportApk: detected WSL")
        val fromWslvar: String? = try {
            val proc = ProcessBuilder("bash", "-c", "wslpath \"\$(wslvar USERPROFILE)\"")
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            if (out.startsWith("/")) out else null
        } catch (e: Exception) {
            null
        }
        if (fromWslvar != null) return File(fromWslvar, "Downloads")

        // Fallback: the only real user folder under /mnt/c/Users
        val skip = setOf("Public", "Default", "Default User", "All Users")
        val users = File("/mnt/c/Users").listFiles()
            ?.filter { it.isDirectory && it.name !in skip && File(it, "Downloads").isDirectory }
            ?: emptyList()
        if (users.size == 1) return File(users[0], "Downloads")
        return null
    }
    return null
}

val exportApkVariant: String = (findProperty("exportVariant") as String?) ?: "debug"
val exportApkDirOverride: String? = (findProperty("EXPORT_APK_DIR") as String?)
    ?: (findProperty("WHEREAMI_EXPORT_DIR") as String?)
    ?: System.getenv("EXPORT_APK_DIR")

tasks.register("exportApk") {
    group = "distribution"
    description = "Builds the $exportApkVariant APK and copies it to the Downloads folder"
    dependsOn("assemble" + exportApkVariant.replaceFirstChar { it.uppercase() })
    doLast {
        val apkDir = layout.buildDirectory.dir("outputs/apk/$exportApkVariant").get().asFile
        val apk = apkDir.listFiles()
            ?.filter { it.isFile && it.extension == "apk" }
            ?.maxByOrNull { it.lastModified() }
            ?: throw GradleException("No APK found in $apkDir")

        val dir: File = if (exportApkDirOverride != null) {
            File(exportApkDirOverride)
        } else {
            detectExportDir() ?: throw GradleException(
                "Could not find a Downloads folder. In Termux, run termux-setup-storage once and try again. " +
                    "Otherwise set EXPORT_APK_DIR=/path/to/Downloads in gradle.properties."
            )
        }

        val stamp = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ENGLISH))
        val suffix = if (exportApkVariant == "debug") "" else "-$exportApkVariant"
        dir.mkdirs()
        val target = File(dir, "${project.rootProject.name}-$stamp$suffix.apk")
        apk.copyTo(target, overwrite = true)
        println("APK exported to: $target")
    }
}
// <<< exportApk <<<
