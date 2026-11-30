import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.roborazzi)
}

// Phone and watch ship as one version: the numbers live only in app/build.gradle.kts (publish-release.ps1 reads them there).
evaluationDependsOn(":app")
val phone = project(":app").extensions.getByType(com.android.build.api.dsl.ApplicationExtension::class.java)

// Data Layer only connects the phone and watch apps when both carry the same applicationId and signing key.
val signingPropsFile: File = rootDir.resolve("../signing/keystore.properties")
val signingProps: Properties? =
  signingPropsFile.takeIf { it.isFile }?.let { f -> Properties().apply { f.reader(Charsets.UTF_8).use(::load) } }

android {
  namespace = "app.ladder.wear"
  compileSdk = 37
  defaultConfig {
    applicationId = "app.ladder"
    minSdk = 30
    targetSdk = 36
    versionCode = phone.defaultConfig.versionCode
    versionName = phone.defaultConfig.versionName
  }
  val releaseSigning = signingProps?.let { props ->
    signingConfigs.create("ladderRelease") {
      storeFile = signingPropsFile.parentFile.resolve(props.getProperty("storeFile"))
      storePassword = props.getProperty("storePassword")
      keyAlias = props.getProperty("keyAlias")
      keyPassword = props.getProperty("keyPassword")
    }
  }
  buildTypes {
    getByName("release") {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = releaseSigning ?: signingConfigs.getByName("debug")
    }
    getByName("debug") {
      releaseSigning?.let { signingConfig = it }
    }
  }
  sourceSets {
    getByName("test") {
      resources.directories.add(rootDir.resolve("../docs/vectors").absolutePath)
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    compose = true
  }
  testOptions {
    unitTests.isIncludeAndroidResources = true
  }
}

kotlin {
  jvmToolchain(17)
}

val shotsDir: File = layout.buildDirectory.dir("outputs/roborazzi").get().asFile
tasks.withType<Test>().configureEach { systemProperty("ladder.shots", shotsDir.absolutePath) }
tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }.configureEach { outputs.dir(shotsDir) }
val copyReviewShots = tasks.register<Copy>("copyReviewShots") {
  from(shotsDir) { include("watch-*.png") }
  into(rootDir.resolve("../.impeccable/review"))
}
tasks.matching { it.name == "recordRoborazziDebug" }.configureEach { finalizedBy(copyReviewShots) }

dependencies {
  implementation(project(":watchlink"))
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.wear.compose.material3)
  implementation(libs.wear.compose.foundation)
  implementation(libs.wear.tiles)
  implementation(libs.wear.protolayout)
  implementation(libs.wear.protolayout.expression)
  implementation(libs.wear.protolayout.material3)
  implementation(libs.wear.complications.data.source.ktx)
  implementation(libs.wear.remote.interactions)
  implementation(libs.androidx.concurrent.futures.ktx)
  implementation(libs.play.services.wearable)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.play.services)
  testImplementation(libs.junit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.robolectric)
  testImplementation(libs.roborazzi)
  testImplementation(libs.roborazzi.compose)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
}
