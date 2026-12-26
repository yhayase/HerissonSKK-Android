plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api("com.ibm.icu:icu4j:77.1")
    testImplementation("junit:junit:4.13.2")
}

// 大量の一時ファイルを使うため、通常の単体テストとは別に実行します。
tasks.register<JavaExec>("checkpointScale") {
    group = "verification"
    description = "共有辞書の大容量入力と分散更新を検証します"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("se.haya.skk.core.sync.checkpoint.CheckpointScaleKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) })
    maxHeapSize = "96m"
}
