plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.anyims"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.anyims"
        minSdk = 34
        targetSdk = 36
        versionCode = 3
        versionName = "0.2.1"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    var hasReleaseSigning = false
    signingConfigs {
        val keystoreFile = System.getenv("ANYIMS_KEYSTORE_PATH")
            ?.takeIf { it.isNotBlank() }
            ?.let { file(it) }
            ?.takeIf { it.isFile }
        val keystorePassword = System.getenv("ANYIMS_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
        val alias = System.getenv("ANYIMS_KEY_ALIAS")?.takeIf { it.isNotBlank() }
        val aliasPassword = System.getenv("ANYIMS_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
        if (keystoreFile != null && keystorePassword != null && alias != null && aliasPassword != null) {
            create("release") {
                storeFile = keystoreFile
                storePassword = keystorePassword
                keyAlias = alias
                keyPassword = aliasPassword
            }
            hasReleaseSigning = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName(if (hasReleaseSigning) "release" else "debug")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        htmlReport = true
        xmlReport = true
        sarifReport = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    compileOnly(project(":hidden-api-stubs"))

    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.fragment:fragment-ktx:1.7.1")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("androidx.recyclerview:recyclerview:1.1.0")
    implementation("androidx.coordinatorlayout:coordinatorlayout:1.1.0")

    testImplementation("junit:junit:4.13.2")
}

// Ensure hidden-api-stubs takes precedence over android.jar's stripped @SystemApi shells
evaluationDependsOn(":hidden-api-stubs")
val stubsJarTask = project(":hidden-api-stubs").tasks.named<org.gradle.jvm.tasks.Jar>("jar")

val strictWarnings = (findProperty("anyims.warningsAsErrors") as? String)?.toBoolean() == true

tasks.withType<JavaCompile>().configureEach {
    dependsOn(stubsJarTask)
    if (strictWarnings) {
        options.compilerArgs.add("-Werror")
    }
    doFirst {
        val stubFile = stubsJarTask.get().archiveFile.get().asFile
        classpath = files(stubFile) + classpath
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(stubsJarTask)
    if (strictWarnings) {
        compilerOptions {
            allWarningsAsErrors.set(true)
        }
    }
    doFirst {
        val stubFile = stubsJarTask.get().archiveFile.get().asFile
        val current = libraries.files.toList()
        libraries.setFrom(listOf(stubFile) + current)
    }
}
