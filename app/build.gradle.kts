plugins {
    alias(libs.plugins.android.application)
}

val isTestApk = project.hasProperty("isTestApk")
val sdkVersion = providers.gradleProperty("VERSION_NAME").getOrElse("1.0")

android {
    namespace = "com.tpstreams.player.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tpstreams.player.app"
        minSdk = 21
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        manifestPlaceholders["launcherActivity"] = if (isTestApk) {
            "com.tpstreams.player.TestPlayerActivity"
        } else {
            "com.tpstreams.player.MainActivity"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (isTestApk) {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        viewBinding = true
    }

    if (isTestApk) {
        sourceSets.named("main") {
            kotlin.directories.add("src/testApk/java")
            res.directories.add("src/testApk/res")
        }
    }
}

if (isTestApk) {
    androidComponents {
        onVariants { variant ->
            variant.outputs.forEach { output ->
                output.outputFileName.set("${sdkVersion}.apk")
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.media3.ui)
    implementation(project(":tpstreams-android-player"))
    implementation(libs.material)
    
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
