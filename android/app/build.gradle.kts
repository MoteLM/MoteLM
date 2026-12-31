import com.android.build.api.variant.impl.VariantOutputImpl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---------------------------------------------------------------------------
// Rust worker library
//
// The JNI library lives in core/crates/worker-android. Gradle builds it per ABI
// with the NDK and copies the .so into the APK. Selected ABIs default to
// arm64-v8a (phones); use -PrustAbis=x86_64 for the emulator or
// -PskipRust=true to build a Kotlin-only APK.
// ---------------------------------------------------------------------------

val repoRoot: File = rootProject.projectDir.parentFile
val coreRoot: File = repoRoot.resolve("core")

val rustAbis: List<String> = (project.findProperty("rustAbis") as String?)
    ?.split(',')
    ?.map(String::trim)
    ?.filter(String::isNotEmpty)
    ?: listOf("arm64-v8a")

val skipRust: Boolean = (project.findProperty("skipRust") as String?)?.toBoolean() ?: false

val ndkVersionUsed = "28.2.13676358"
val sdkDir: File = File(
    System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: androidComponents.sdkComponents.sdkDirectory.get().asFile.absolutePath
)
val ndkDir: File = sdkDir.resolve("ndk/$ndkVersionUsed")
val hostTag: String = when {
    System.getProperty("os.name").lowercase().contains("win") -> "windows-x86_64"
    System.getProperty("os.name").lowercase().contains("mac") -> "darwin-x86_64"
    else -> "linux-x86_64"
}
val exeSuffix = if (hostTag.startsWith("windows")) ".exe" else ""
val cmdSuffix = if (hostTag.startsWith("windows")) ".cmd" else ""
val ndkHost: File = ndkDir.resolve("toolchains/llvm/prebuilt/$hostTag")

data class RustAbi(val abi: String, val triple: String, val clangTriple: String, val archDir: String)

val allRustAbis = listOf(
    RustAbi("arm64-v8a", "aarch64-linux-android", "aarch64-linux-android", "aarch64-linux-android"),
    RustAbi("x86_64", "x86_64-linux-android", "x86_64-linux-android", "x86_64-linux-android"),
    RustAbi("armeabi-v7a", "armv7-linux-androideabi", "armv7a-linux-androideabi", "arm-linux-androideabi"),
)

val selectedAbis = allRustAbis.filter { it.abi in rustAbis }
val rustJniLibs = layout.buildDirectory.dir("rustJniLibs")

val rustTasks = selectedAbis.map { abi ->
    val envPrefix = abi.triple.uppercase().replace('-', '_')
    val ccPrefix = abi.triple.replace('-', '_')
    val clang = "$ndkHost/bin/${abi.clangTriple}24-clang"
    tasks.register<Exec>("buildRust-${abi.abi}") {
        group = "rust"
        description = "Build the Rust worker library for ${abi.abi}"
        workingDir = coreRoot
        environment("ANDROID_NDK_HOME", ndkDir.absolutePath)
        // Opt-in Vulkan backend: `gradlew assembleDebug -Pvulkan=true`.
        environment(
            "BICYCLE_LLAMA_VULKAN",
            if ((project.findProperty("vulkan") as String?)?.toBoolean() == true) "1" else "0",
        )
        // Host toolchain for the Vulkan shader generator (see llama-sys build.rs).
        environment("BICYCLE_HOST_CC", project.findProperty("hostCc") as String? ?: "")
        environment("BICYCLE_HOST_CXX", project.findProperty("hostCxx") as String? ?: "")
        environment("BICYCLE_GLSLC", project.findProperty("glslc") as String? ?: "")
        environment("BICYCLE_VULKAN_INCLUDE", project.findProperty("vulkanInclude") as String? ?: "")
        environment("CARGO_TARGET_${envPrefix}_LINKER", "$clang$cmdSuffix")
        environment("CC_$ccPrefix", "$clang$cmdSuffix")
        environment("CXX_$ccPrefix", "$clang++$cmdSuffix")
        environment("AR_$ccPrefix", "$ndkHost/bin/llvm-ar$exeSuffix")
        environment("RANLIB_$ccPrefix", "$ndkHost/bin/llvm-ranlib$exeSuffix")
        commandLine(
            "cargo", "build", "-p", "bicycle-worker-android",
            "--target", abi.triple, "--release"
        )
        inputs.dir(coreRoot.resolve("crates"))
        inputs.file(coreRoot.resolve("Cargo.toml"))
        outputs.file(coreRoot.resolve("target/${abi.triple}/release/libbicycle_worker_android.so"))
    }
}

val syncRustTasks = selectedAbis.map { abi ->
    tasks.register<Copy>("syncRust-${abi.abi}") {
        dependsOn("buildRust-${abi.abi}")
        from(coreRoot.resolve("target/${abi.triple}/release/libbicycle_worker_android.so"))
        into(rustJniLibs.map { it.dir(abi.abi) })
    }
}

tasks.named("preBuild") {
    if (!skipRust) {
        dependsOn(syncRustTasks)
    }
}

// ---------------------------------------------------------------------------

// Release signing: android/keystore.properties (gitignored) points at the JKS.
val keystoreProperties = Properties()
val keystorePropertiesFile = rootProject.file("keystore.properties")
if (keystorePropertiesFile.exists()) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}
val requireReleaseSigning = (project.findProperty("requireReleaseSigning") as String?)?.toBoolean() == true ||
    System.getenv("BICYCLE_REQUIRE_RELEASE_SIGNING") == "1"
if (requireReleaseSigning && !keystorePropertiesFile.exists()) {
    throw GradleException(
        "已要求正式发布签名（requireReleaseSigning / BICYCLE_REQUIRE_RELEASE_SIGNING），" +
            "但缺少 android/keystore.properties；请按 docs/android-release-signing.md 配置。",
    )
}

tasks.register("verifyReleaseSigning") {
    group = "verification"
    description = "校验正式发布签名配置（android/keystore.properties）是否完整"
    doLast {
        if (!keystorePropertiesFile.exists()) {
            throw GradleException(
                "缺少 android/keystore.properties；正式发布前必须配置签名，详见 docs/android-release-signing.md。",
            )
        }
        val required = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
        val missing = required.filter { (keystoreProperties[it] as String?).isNullOrBlank() }
        if (missing.isNotEmpty()) {
            throw GradleException("keystore.properties 缺少字段：${missing.joinToString()}")
        }
        val storeFile = rootProject.file(keystoreProperties["storeFile"] as String)
        if (!storeFile.isFile) {
            throw GradleException("keystore 文件不存在：${storeFile.absolutePath}")
        }
        logger.lifecycle(
            "正式发布签名配置校验通过：${storeFile.name} / alias=${keystoreProperties["keyAlias"]}",
        )
    }
}

// Version info shown in the packaged APK name:
// Bicycle-Worker-v0.2.0-<git hash>-arm64-v8a-release.apk
val appVersionName = "0.2.0"
// providers.exec keeps the git lookup off the configuration-time process API
// (deprecated in Gradle 9, an error in Gradle 11).
val gitHash: String = runCatching {
    providers.exec {
        commandLine("git", "rev-parse", "--short=7", "HEAD")
        workingDir = repoRoot
    }.standardOutput.asText.get().trim()
}.getOrDefault("")
    .ifEmpty { "nogit" }

android {
    namespace = "dev.bicycle.app"
    compileSdk = 36
    ndkVersion = ndkVersionUsed

    defaultConfig {
        applicationId = "dev.bicycle.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Shown on the settings page so a tester can tell builds apart.
        buildConfigField("String", "GIT_HASH", "\"$gitHash\"")
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 无 keystore.properties 时回退 debug 签名仅用于本地/测试构建，禁止用于正式发布。
            val releaseSigning = signingConfigs.findByName("release")
            if (releaseSigning == null) {
                logger.warn(
                    "警告：未配置 android/keystore.properties，release 构建使用 debug 签名，仅用于测试，不能作为正式发布包。",
                )
            }
            signingConfig = releaseSigning ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // AGP 9 rejects Provider instances in the source set API; the Rust
    // library dir is a plain path (preBuild depends on syncRust-* tasks).
    sourceSets["main"].jniLibs.directories.add(rustJniLibs.get().asFile.absolutePath)

    buildFeatures {
        aidl = true
        compose = true
        // GIT_HASH is exposed through BuildConfig.
        buildConfig = true
    }
}

// Self-describing APK names: app, version, commit and ABI, e.g.
// Bicycle-Worker-v0.2.0-39619f8-arm64-v8a-release.apk
androidComponents {
    onVariants(selector().all()) { variant ->
        variant.outputs.forEach { output ->
            val name = listOf(
                "Bicycle-Worker",
                "v$appVersionName",
                gitHash,
                rustAbis.joinToString("-"),
                variant.buildType ?: "unknown",
            ).joinToString("-") + ".apk"
            (output as VariantOutputImpl).outputFileName.set(name)
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Versions come from gradle/libs.versions.toml.
    implementation(libs.androidx.core.ktx)
    // Per-app language selection on Android 12 and lower (AndroidX backport).
    implementation(libs.androidx.appcompat)

    // Compose UI (single activity, Material 3, Navigation Compose).
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    // Pure-Java QR decoding; the camera preview uses the platform Camera2 API.
    implementation(libs.zxing.core)
    testImplementation(libs.junit)
    // The real org.json implementation for JVM unit tests: the mockable
    // android.jar only stubs it ("Method ... not mocked").
    testImplementation(libs.org.json)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
