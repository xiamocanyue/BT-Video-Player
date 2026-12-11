import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// Default uses the installed NDK. For AGP-managed CMake, install it in the SDK
// (or set cmake.dir in local.properties) and pass -PbtplayerUseCmake=true.
val useCmake = providers.gradleProperty("btplayerUseCmake").map(String::toBoolean).orElse(false).get()

// Extract only arm64-v8a native .so libraries from the libmpv AAR (excluding its Java wrapper libplayer.so).
val libmpvNative by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
abstract class ExtractLibmpvNative : DefaultTask() {
    @get:InputFile
    abstract val archive: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:javax.inject.Inject
    abstract val archives: ArchiveOperations

    @get:javax.inject.Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun extract() {
        files.sync {
            from(archives.zipTree(archive)) {
                include("jni/arm64-v8a/*.so")
                exclude("**/libplayer.so") // JNI bridge for the AAR's Android wrapper
                eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) }
                includeEmptyDirs = false
            }
            into(outputDirectory)
        }
    }
}

android {
    namespace = "com.btplayer.app"
    compileSdk = 36
    buildToolsVersion = "35.0.0"
    ndkVersion = "29.0.13846066"

    defaultConfig {
        applicationId = "com.btplayer.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            if (useCmake) cmake.arguments += "-DANDROID_STL=none"
            else ndkBuild.arguments += "APP_STL=none"
        }
    }

    externalNativeBuild {
        if (useCmake) cmake.path = file("src/main/cpp/CMakeLists.txt")
        else ndkBuild.path = file("src/main/java/com/btplayer/app/engine/bt/native/Android.mk")
    }

    buildFeatures {
        compose = true
    }

    buildTypes {
        release {
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

androidComponents {
    onVariants { variant ->
        val extract = tasks.register<ExtractLibmpvNative>("extract${variant.name.replaceFirstChar(Char::uppercaseChar)}LibmpvNative") {
            archive.set(layout.file(libmpvNative.elements.map { it.single().asFile }))
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(extract, ExtractLibmpvNative::outputDirectory)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", layout.projectDirectory.dir("schemas").asFile.path)
}

dependencies {
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.icons)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.webkit)
    implementation(libs.material.android)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.okhttp)
    implementation(libs.okhttpDoh)
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    testImplementation(libs.snakeYamlEngine)
    implementation(libs.jsoup)
    implementation(libs.zxing.core)
    implementation(libs.coil.compose)
    implementation(libs.libtorrent.java)
    runtimeOnly(libs.libtorrent.arm64)
    libmpvNative(variantOf(libs.libmpv) { artifactType("aar") })
}
