import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 検証スクリプトでは SDK ごとに JVM を分け、Robolectric のネイティブ資源競合を避けます。
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(17))
    })
    providers.gradleProperty("robolectric.enabledSdks").orNull?.let {
        systemProperty("robolectric.enabledSdks", it)
    }
    providers.environmentVariable("SKK_CI_ROBOLECTRIC_DIR").orNull?.let {
        val dependencyDir = File(it)
        require(dependencyDir.isAbsolute && dependencyDir.isDirectory) {
            "SKK_CI_ROBOLECTRIC_DIR に既存のディレクトリの絶対パスを指定してください: $it"
        }
        systemProperty("robolectric.dependency.dir", dependencyDir.absolutePath)
    }
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

android {
    namespace = "se.haya.skk"
    compileSdk = 36
    defaultConfig {
        applicationId = "se.haya.skk"
        minSdk = 26
        targetSdk = 36
        versionCode = 6
        versionName = "0.1.5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        create("benchmark") {
            initWith(getByName("release"))
            applicationIdSuffix = ".benchmark"
            versionNameSuffix = "-benchmark"
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    packaging {
        resources.pickFirsts += "META-INF/icu-LICENSE.txt"
    }
}

dependencies {
    constraints {
        testImplementation("com.google.guava:guava:33.7.2-jre") {
            because("Robolectric の推移依存に含まれる GHSA-xxph-c9ww-hj94 の修正済み版以上を使います")
        }
        testImplementation("org.bouncycastle:bcprov-jdk18on:1.85") {
            because("Robolectric の推移依存に含まれる GHSA-qp49-qgx5-5m26 などの修正済み版以上を使います")
        }
    }
    implementation(project(":core"))
    implementation("androidx.work:work-runtime:2.10.1")
    implementation("com.google.android.gms:play-services-auth:21.3.0")
    implementation("androidx.preference:preference:1.2.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.mikepenz:iconics-core:5.4.0")
    implementation("com.mikepenz:google-material-typeface:4.0.0.3-kotlin@aar")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    androidTestImplementation(project(":core"))
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-contrib:3.6.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.4.0")
}
