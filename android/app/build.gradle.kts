plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val syncNotices = tasks.register<Sync>("syncNotices") {
    val repo = rootProject.projectDir.parentFile
    into(layout.buildDirectory.dir("generated/recompNotices/licenses"))
    from(repo) { include("LICENSE", "BRANDING.md", "THIRD_PARTY_NOTICES.md") }
    from(repo.resolve("LICENSES")) { include("*.txt") }
}

val syncCuratedShaders = tasks.register<Copy>("syncCuratedShaders") {
    from(rootProject.file("../shaders"))
    into(layout.buildDirectory.dir("generated/recompShaders/shaders"))
}

val syncCompilerHeaders = tasks.register<Copy>("syncCompilerHeaders") {
    into(layout.buildDirectory.dir("generated/recompCompilerHeaders/compiler_headers"))
    from(rootProject.file("../core/compiler/shim_include")) {
        into("shim")
    }
    from(rootProject.file("../core/include")) {
        include("recomp_cart_abi.h")
        into("abi")
    }
    from(rootProject.file("../third_party/gb-recompiled/runtime/include")) {
        include("gbrt.h", "gbrt_host_configuration.h")
        into("runtime")
    }
}

android {
    namespace = "com.recompboy"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.recompboy"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "0.5.0-m5"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++20"
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                )
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            // Required for W^X-compliant nativeLibraryDir execution (M4 compiler binaries)
            // and clean extraction of libgbrt.so / liblibrashader.so.
            useLegacyPackaging = true
        }
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(layout.buildDirectory.dir("generated/recompNotices"))
            assets.srcDir(layout.buildDirectory.dir("generated/recompShaders"))
            assets.srcDir(layout.buildDirectory.dir("generated/recompCompilerHeaders"))
        }
    }
}

val verifyLibrashaderBundled = tasks.register("verifyLibrashaderBundled") {
    doLast {
        val so = file("src/main/jniLibs/arm64-v8a/liblibrashader.so")
        val strict = project.hasProperty("requireLibrashader") ||
            gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
        if (!so.isFile) {
            val msg = "Missing ${so.path}. Run ./tools/build_librashader_android.sh to bundle arm64-v8a librashader shaders."
            if (strict) {
                throw GradleException(msg)
            } else {
                logger.warn("WARNING: $msg (APK will fall back to Sharp Nearest passthrough)")
            }
        } else {
            logger.lifecycle("Bundling liblibrashader.so (${so.length() / 1024} KiB)")
        }
    }
}

tasks.named("preBuild") {
    dependsOn(syncNotices, syncCuratedShaders, syncCompilerHeaders, verifyLibrashaderBundled)
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.12.0")
}
