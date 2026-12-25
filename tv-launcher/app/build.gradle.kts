import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val externalKeystorePropsFile = System.getenv("TVWARE_KEYSTORE_PROPERTIES")
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.let(::file)
require(externalKeystorePropsFile == null || externalKeystorePropsFile.exists()) {
    "TVWARE_KEYSTORE_PROPERTIES points to a missing file"
}
val keystorePropsFile = externalKeystorePropsFile ?: rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use(::load)
    }
}

val releaseBuildNumber = providers.gradleProperty("launcherBuildNumber").orNull?.let { value ->
    requireNotNull(value.toIntOrNull()?.takeIf { it in 1 until 2_100_000_000 }) {
        "launcherBuildNumber must be a positive Android build number"
    }
}

// Local release builds record their number so CI can always pick a higher one.
val launcherVersionFile = rootProject.file("version.txt")
if (releaseBuildNumber != null && System.getenv("CI") == null) {
    tasks.configureEach {
        if (name == "assembleRelease" || name == "assembleDebug") {
            doFirst { launcherVersionFile.writeText(releaseBuildNumber.toString()) }
        }
    }
}

android {
    namespace = "com.tvware.launcher"
    compileSdk = 35

    defaultConfig {
        // Parallel fork build: installs next to upstream com.tvware.launcher.
        applicationId = "com.rslnmzhn.tvware.lrclib"
        minSdk = 31
        targetSdk = 35
        versionCode = (releaseBuildNumber ?: 0) + 1
        versionName = "1.0.${releaseBuildNumber ?: 0}"
        versionNameSuffix = "-lrclib"
        buildConfigField("boolean", "SELF_UPDATE_ENABLED", "false")
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.tv.material)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.zxing.core)
}
