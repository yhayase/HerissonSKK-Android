pluginManagement {
    repositories {
        if (providers.environmentVariable("SKK_CI_CENTRAL_MIRROR").orNull == "1") {
            // Android のプラグインと依存は Google Maven、Central の依存はミラーから取得します。
            google {
                content {
                    includeGroupByRegex("com[.]android([.].*)?")
                    includeGroupByRegex("androidx[.].*")
                    includeGroup("com.google.testing.platform")
                    includeGroup("com.google.android.material")
                }
            }
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        } else {
            google()
            mavenCentral()
            gradlePluginPortal()
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (providers.environmentVariable("SKK_CI_CENTRAL_MIRROR").orNull == "1") {
            google {
                content {
                    includeGroupByRegex("com[.]android([.].*)?")
                    includeGroupByRegex("androidx[.].*")
                    includeGroup("com.google.testing.platform")
                    includeGroup("com.google.android.material")
                    includeGroup("com.google.android.gms")
                    includeModule("com.google.android.apps.common.testing.accessibility.framework",
                        "accessibility-test-framework")
                }
            }
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        } else {
            google()
            mavenCentral()
        }
    }
}
rootProject.name = "skk-android"
include(":app")
include(":test-editor")
include(":core")
