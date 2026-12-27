import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val versionPropsText = providers.fileContents(
    rootProject.layout.projectDirectory.file("version.properties")
).asText.get()
val versionProps = Properties().apply {
    load(versionPropsText.reader())
}
val appVersionCode = versionProps.getProperty("VERSION_CODE")?.trim()?.toIntOrNull()
    ?: error("Invalid or missing VERSION_CODE in version.properties")
val appVersionName = versionProps.getProperty("VERSION_NAME")?.trim()?.takeIf { it.isNotEmpty() }
    ?: error("Invalid or missing VERSION_NAME in version.properties")

val keystorePropertiesText = providers.fileContents(
    rootProject.layout.projectDirectory.file("keystore.properties")
).asText.orNull
val keystoreProps = Properties().apply {
    if (keystorePropertiesText != null) {
        load(keystorePropertiesText.reader())
    }
}

fun signingSetting(propKey: String, envKey: String): String? =
    providers.environmentVariable(envKey).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: keystoreProps.getProperty(propKey)?.trim()?.takeIf { it.isNotEmpty() }

val releaseStoreFilePath = signingSetting("storeFile", "PCX_KEYSTORE_FILE")
val releaseStorePassword = signingSetting("storePassword", "PCX_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingSetting("keyAlias", "PCX_KEY_ALIAS")
val releaseKeyPassword = signingSetting("keyPassword", "PCX_KEY_PASSWORD")

val releaseKeystoreFile = releaseStoreFilePath?.let { path ->
    val candidate = File(path)
    if (candidate.isAbsolute) candidate else rootProject.file(path)
}

val missingReleaseSigningItems = buildList {
    if (releaseStoreFilePath == null) {
        add("storeFile (or env PCX_KEYSTORE_FILE)")
    } else if (releaseKeystoreFile == null || !releaseKeystoreFile.isFile) {
        add("existing keystore file for storeFile")
    }
    if (releaseStorePassword == null) add("storePassword (or env PCX_KEYSTORE_PASSWORD)")
    if (releaseKeyAlias == null) add("keyAlias (or env PCX_KEY_ALIAS)")
    if (releaseKeyPassword == null) add("keyPassword (or env PCX_KEY_PASSWORD)")
}
val hasReleaseSigning = missingReleaseSigningItems.isEmpty()

android {
    namespace = "com.potato.player"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.potato.player"
        minSdk = 24
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            resValue("string", "app_name", "PCX Player")
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            resValue("string", "app_name", "PCX Player Debug")
            versionNameSuffix = "-debug"
        }
    }

    androidComponents {
        onVariants(selector().withBuildType("debug")) { variant ->
            variant.applicationId.set("com.potato.debug")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
        freeCompilerArgs += listOf("-Xskip-metadata-version-check")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    repositories {
        flatDir { dirs(rootProject.file("libs")) }
    }

}

dependencies {
    implementation(fileTree(mapOf("dir" to rootProject.file("libs"), "include" to listOf("mpv-android-lib-v1.0.0-trimmed.aar"))))

    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    debugImplementation(libs.androidx.ui.tooling)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}

tasks.configureEach {
    if (
        name == "preReleaseBuild" ||
        name == "assembleRelease" ||
        name.startsWith("packageRelease") ||
        name.startsWith("bundleRelease") ||
        name.startsWith("signRelease") ||
        name.startsWith("validateSigningRelease")
    ) {
        doFirst {
            if (!hasReleaseSigning) {
                throw GradleException(
                    "Release signing credentials are unavailable (${missingReleaseSigningItems.joinToString(", ")}). " +
                        "Configure keystore.properties in the project root or set PCX_KEYSTORE_FILE, " +
                        "PCX_KEYSTORE_PASSWORD, PCX_KEY_ALIAS, and PCX_KEY_PASSWORD."
                )
            }
        }
    }
}
