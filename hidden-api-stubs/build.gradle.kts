import java.util.Properties

plugins {
    id("java-library")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

val sdkDir: String = run {
    val localProps = rootProject.projectDir.resolve("local.properties")
    val props = Properties()
    if (localProps.exists()) {
        localProps.inputStream().use { props.load(it) }
    }
    props.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: ""
}

dependencies {
    compileOnly(files("$sdkDir/platforms/android-36/android.jar"))
}
