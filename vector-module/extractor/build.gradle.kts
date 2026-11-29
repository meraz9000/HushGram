plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-Xcontext-parameters")
    }
}

sourceSets {
    main {
        kotlin {
            srcDir("patches-src")
        }
    }
}

application {
    mainClass.set("com.pixelroot.hushgram.extractor.ExtractorMainKt")
}

dependencies {
    implementation("com.android.tools.smali:smali-dexlib2:3.0.9")
    implementation("com.android.tools.smali:smali:3.0.9")
    implementation("com.google.code.gson:gson:2.11.0")
}
