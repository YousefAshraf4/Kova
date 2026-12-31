plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.compose)
    alias(libs.plugins.composeCompiler)
}

// Windows, macOS and Linux. Needs ffmpeg on the PATH or in KOVA_FFMPEG until it is bundled.
kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":ui"))
    implementation(compose.desktop.currentOs)
    implementation(libs.coroutines.swing)
}

compose.desktop {
    application {
        mainClass = "app.kova.MainKt"
        nativeDistributions {
            targetFormats(org.jetbrains.compose.desktop.application.dsl.TargetFormat.Msi, org.jetbrains.compose.desktop.application.dsl.TargetFormat.Dmg, org.jetbrains.compose.desktop.application.dsl.TargetFormat.Deb)
            packageName = "Kova"
            packageVersion = "1.0.0"
        }
    }
}
