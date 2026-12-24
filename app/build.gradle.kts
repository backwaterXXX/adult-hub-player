import dev.detekt.gradle.Detekt
import java.io.FileInputStream
import java.util.Properties
import org.jlleitschuh.gradle.ktlint.reporter.ReporterType

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.detekt)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

android {
    namespace = "com.adulthub.tv"
    compileSdk = 37
    compileSdkMinor = 1
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.adulthub.tv"
        minSdk = 28
        targetSdk = 37
        versionCode = 125
        versionName = "0.1.125"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val updateOwner = providers.environmentVariable("UPDATE_GITHUB_OWNER")
            .orElse(providers.gradleProperty("updateGithubOwner"))
            .orElse("backwaterXXX")
            .get()
        val updateRepo = providers.environmentVariable("UPDATE_GITHUB_REPO")
            .orElse(providers.gradleProperty("updateGithubRepo"))
            .orElse("adult-hub-player")
            .get()
        buildConfigField("String", "UPDATE_GITHUB_OWNER", "\"$updateOwner\"")
        buildConfigField("String", "UPDATE_GITHUB_REPO", "\"$updateRepo\"")
    }

    flavorDimensions += "device"
    productFlavors {
        create("tv") {
            dimension = "device"
            applicationId = "com.adulthub.tv"
            buildConfigField("String", "CLIENT_NAME", "\"Adult Hub TV\"")
            buildConfigField("String", "DEVICE_NAME", "\"Android TV\"")
            // Backend accepts client_platform only as web|desktop|android_tv|android|unknown.
            buildConfigField("String", "CLIENT_PLATFORM", "\"android_tv\"")
            buildConfigField("String", "UPDATE_MANIFEST_ASSET", "\"stable.json\"")
        }
        create("mobile") {
            dimension = "device"
            applicationId = "com.adulthub.mobile"
            buildConfigField("String", "CLIENT_NAME", "\"Adult Hub Mobile\"")
            buildConfigField("String", "DEVICE_NAME", "\"Android Mobile\"")
            buildConfigField("String", "CLIENT_PLATFORM", "\"android\"")
            buildConfigField("String", "UPDATE_MANIFEST_ASSET", "\"stable-mobile.json\"")
        }
    }

    signingConfigs {
        create("release") {
            val keystorePropertiesFile = rootProject.file("keystore.properties")
            if (keystorePropertiesFile.exists()) {
                val properties = Properties().apply {
                    FileInputStream(keystorePropertiesFile).use { load(it) }
                }
                storeFile = rootProject.file(properties.getProperty("storeFile", "release.jks"))
                storePassword = properties.getProperty("storePassword")
                keyAlias = properties.getProperty("keyAlias")
                keyPassword = properties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
            // Debug builds remain installable without access to the release key.
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val keystorePropertiesFile = rootProject.file("keystore.properties")
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            // Unit tests exercise production code that calls android.util.Log through AppLog;
            // without defaults the android.jar stub throws "not mocked".
            isReturnDefaultValues = true
        }
    }

    lint {
        lintConfig = file("lint.xml")
        abortOnError = true
        checkReleaseBuilds = true
    }
}

tasks.configureEach {
    if (name == "packageTvRelease" || name == "packageMobileRelease") {
        doFirst {
            check(rootProject.file("keystore.properties").isFile) {
                "Release APK packaging requires keystore.properties; refusing to sign with the debug key."
            }
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.tv.material)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.compose.material.icons.extended)

    // Koin
    implementation(libs.koin.android)
    implementation(libs.koin.androidx.compose)

    // Image loading
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // Media3 / ExoPlayer
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource.okhttp)

    // Coroutines & Serialization
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Networking / Retrofit
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.kotlinx.serialization)
    implementation(libs.okhttp)

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}

detekt {
    toolVersion.set(libs.versions.detekt)
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    baseline = file("$rootDir/config/detekt/baseline.xml")
    // The custom yml only overrides thresholds; the default rule sets (potential-bugs,
    // exceptions, coroutines, naming, empty-blocks, ...) run on top of it. Rules that do
    // not fit a Compose/Android codebase are switched off inside the yml, deliberately.
    buildUponDefaultConfig = true
    allRules = false
}

tasks.withType<Detekt>().configureEach {
    reports {
        html.required.set(true)
        sarif.required.set(true)
    }
}

// Coverage reports are generated on demand (`koverHtmlReportTvDebug`,
// `koverHtmlReportMobileDebug`, or `koverHtmlReport` for both flavors). They are not part of
// the CI gate because the unit suite already runs there; this exists to make gaps visible.
kover {
    reports {
        filters {
            excludes {
                classes("*.BuildConfig", "*ComposableSingletons*")
            }
        }
    }
}

ktlint {
    version.set(libs.versions.ktlintEngine)
    android.set(true)
    outputToConsole.set(true)
    ignoreFailures.set(false)
    reporters {
        reporter(ReporterType.PLAIN)
        reporter(ReporterType.HTML)
        reporter(ReporterType.SARIF)
    }
}
