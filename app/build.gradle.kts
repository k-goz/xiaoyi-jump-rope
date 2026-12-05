import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.xiaoyi.jumprope"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.xiaoyi.jumprope"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 2
        versionName = "1.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val localKeystore = rootProject.file("keystore/xiaoyi-release.jks")
    val hasLocalKeystore = localKeystore.exists()
    val localSigningProperties = Properties().apply {
        val file = rootProject.file("keystore/signing.properties")
        if (file.isFile) file.inputStream().use { load(it) }
    }

    fun signingValue(property: String, environment: String): String =
        providers.environmentVariable(environment).orNull
            ?: localSigningProperties.getProperty(property)
            ?: error("Missing $environment. Set it or configure keystore/signing.properties.")

    signingConfigs {
        if (hasLocalKeystore) {
            create("familySigning") {
                storeFile = localKeystore
                storePassword = signingValue("storePassword", "XIAOYI_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "XIAOYI_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "XIAOYI_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // 若本机存在固定自用签名则使用，保证覆盖升级不丢记录；外部开发者克隆后可直接用默认 debug 签名构建
            if (hasLocalKeystore) {
                signingConfig = signingConfigs.getByName("familySigning")
            }
        }
        release {
            isMinifyEnabled = false
            if (hasLocalKeystore) {
                signingConfig = signingConfigs.getByName("familySigning")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("tflite", "task", "litertlm")
    }

    testOptions {
        animationsDisabled = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.camera.video)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.mediapipe.tasks.vision)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.json:json:20240303")

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
