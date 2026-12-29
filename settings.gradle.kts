plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "hbmartin-detekt-rules"

dependencyResolutionManagement {
    repositories {
        // Only realCodeTest needs these, to resolve the types that the Android app it lints uses.
        exclusiveContent {
            forRepository { google() }
            filter {
                includeGroupAndSubgroups("androidx")
                includeGroup("com.google.android.material")
            }
        }
        mavenCentral()
    }
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
