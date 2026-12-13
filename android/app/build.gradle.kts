plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "app.jukebox"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.jukebox"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":core"))
    implementation(libs.media3.exoplayer)
    implementation(libs.coroutines.android)
    implementation(libs.zxing.core)
    runtimeOnly(libs.slf4j.nop)
}

// Copia la web compilada (web/dist) a assets/web del APK. Si no existe, el APK compila igualmente (sin web).
val copyWeb = tasks.register<Sync>("copyWeb") {
    from(rootProject.layout.projectDirectory.dir("../web/dist"))
    into(layout.buildDirectory.dir("generated/web-assets/web"))
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(copyWeb) }

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addStaticSourceDirectory(layout.buildDirectory.dir("generated/web-assets").get().asFile.path)
    }
}
