plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "in.nishantapps.vesper"
    compileSdk = 37
    defaultConfig {
        applicationId = "in.nishantapps.vesper"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.1.2"
    }
    packaging { jniLibs.keepDebugSymbols.add("**/libflacidal.so") }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}
dependencies {
    constraints {
        implementation("com.google.guava:guava:33.7.2-android") {
            because("CVE-2026-102554")
        }
    }

    implementation("net.java.dev.jna:jna:5.17.0@aar")
    implementation("com.github.MetrolistGroup.innertubex:innertubex:v0.13.2")
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.json)
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("androidx.media3:media3-transformer:1.5.1")
    implementation("androidx.media3:media3-effect:1.5.1")
    implementation("androidx.palette:palette-ktx:1.0.0")
    implementation("org.brotli:dec:0.1.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260719")
}


// Share the canonical release notes between GitHub releases and the offline UI.
abstract class BundleReleaseNotes : DefaultTask() {
    @get:InputFile
    abstract val changelog: RegularFileProperty
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty
    @TaskAction
    fun bundle() {
        val dir=outputDir.get().asFile
        dir.mkdirs()
        changelog.get().asFile.copyTo(dir.resolve("CHANGELOG.md"),overwrite=true)
    }
}
val bundleReleaseNotes=tasks.register<BundleReleaseNotes>("bundleReleaseNotes") {
    changelog.set(rootProject.layout.projectDirectory.file("CHANGELOG.md"))
    outputDir.set(layout.buildDirectory.dir("generated/releaseNotes/assets"))
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(bundleReleaseNotes,BundleReleaseNotes::outputDir)
}
