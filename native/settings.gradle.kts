pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "tsf-music-native"

include(":app")
include(":core:model")
include(":core:designsystem")
include(":core:testing")
include(":core:network")
include(":core:search")
include(":core:mindbeat")
include(":core:audio")
include(":core:database")
include(":feature:core")
include(":feature:ai")
