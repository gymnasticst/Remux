plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.rustterm.terminal"
    compileSdk = 35

    // VERSION at the repository root is the single source of the release version.
    val appVersion = rootProject.file("../VERSION").readText().trim()
    val versionParts = appVersion.split(".").map { it.toInt() }

    defaultConfig {
        applicationId = "io.rustterm.app"
        minSdk = 26
        targetSdk = 35
        // 0.5.7 -> 507: monotonic as long as releases only go up.
        versionCode = versionParts[0] * 10_000 + versionParts[1] * 100 + versionParts[2]
        versionName = appVersion
        buildConfigField("boolean", "RUSTTERM_FULL_BUNDLE", "false")
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    // A fixed debug key so every CI build can be installed over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { buildConfig = true }

    // Bundle only the version-pinned, generated Termux Android PRoot runtime (arm64 + x86_64).
    sourceSets["main"].jniLibs.srcDirs("src/main/jniLibs", "build/generated/proot-libs")
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // These ELF executables are renamed as .so so Android extracts them;
            // stripping their unusual headers may make PRoot unlaunchable.
            keepDebugSymbols += listOf("**/libproot*.so", "**/libtalloc.so", "**/libandroid-shmem.so")
        }
    }
}

dependencies {
    implementation("org.tukaani:xz:1.10")
    testImplementation("junit:junit:4.13.2")
}

// Builds crates/term-core (Rust) into src/main/jniLibs/<abi>/libterm_core.so.
// Requires: rustup target add aarch64-linux-android x86_64-linux-android,
// cargo install cargo-ndk, ANDROID_NDK_HOME set.
val cargoBuild = tasks.register<Exec>("cargoBuild") {
    workingDir = file("../../crates/term-core")
    commandLine(
        "cargo", "ndk", "-t", "arm64-v8a", "-t", "x86_64", "--platform", "26",
        "-o", file("src/main/jniLibs").absolutePath,
        "build", "--release", "--features", "jni-api"
    )
}

// The build fails closed if packages, SHA-256, ELF ABI, loader or dependencies are wrong.
val prepareProot = tasks.register<Exec>("prepareAndroidProot") {
    workingDir = rootProject.projectDir
    commandLine(
        "python3", "tools/prepare_android_proot.py",
        "--abi", "all",
        "--output-root", file("build/generated/proot-libs").absolutePath,
        "--cache", file("build/proot-downloads").absolutePath,
    )
}

// AGP creates these tasks after this script is evaluated: hook by name lazily.
tasks.configureEach {
    if (name == "preBuild") dependsOn(cargoBuild, prepareProot)
    if (name == "mergeDebugNativeLibs" || name == "mergeReleaseNativeLibs") dependsOn(prepareProot)
}
