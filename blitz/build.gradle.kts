plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    `maven-publish`
}

group = "app.tryblitz"
version = "0.1.0"

android {
    namespace = "app.tryblitz.sdk"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    // Google Play's own two small libraries: what an install came from, and Google's word that a copy is genuine.
    implementation("com.android.installreferrer:installreferrer:2.2")
    implementation("com.google.android.play:integrity:1.7.0")
    // The app's own Play Billing Library is used, whichever version it has (5 to 9). The SDK doesn't bring one.
    compileOnly("com.android.billingclient:billing:7.1.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "app.tryblitz"
            artifactId = "sdk"
            version = project.version.toString()

            afterEvaluate {
                from(components["release"])
            }
        }
    }
}
