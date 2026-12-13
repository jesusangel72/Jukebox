plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

application { mainClass.set("app.jukebox.dev.MainKt") }

dependencies {
    implementation(project(":core"))
    implementation(libs.jaudiotagger)
    runtimeOnly(libs.slf4j.simple)
}

tasks.named<JavaExec>("run") { jvmArgs("--enable-native-access=ALL-UNNAMED") }
