import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.roborazzi)
}

// Without the key file (another machine), builds fall back to the per-machine debug key.
val signingPropsFile: File = rootDir.resolve("../signing/keystore.properties")
val signingProps: Properties? =
  signingPropsFile.takeIf { it.isFile }?.let { f -> Properties().apply { f.reader(Charsets.UTF_8).use(::load) } }

// Firebase project id / Web API key become BuildConfig defaults so the user never types them on the phone.
// The file stays out of git; without it the fields are empty and the settings screen asks for them.
@Suppress("UNCHECKED_CAST")
val firebase: Pair<String, String> = rootDir.resolve("../google-services.json").takeIf { it.isFile }?.let { f ->
  val root = groovy.json.JsonSlurper().parse(f, "UTF-8") as Map<String, Any?>
  val projectId = (root["project_info"] as Map<String, Any?>)["project_id"] as String
  val clients = root["client"] as List<Map<String, Any?>>
  val key = clients.firstNotNullOfOrNull { c -> (c["api_key"] as? List<Map<String, Any?>>)?.firstOrNull()?.get("current_key") as? String } ?: ""
  projectId to key
} ?: ("" to "")

// Web OAuth client id (public, not a secret) that Credential Manager needs as serverClientId. oauth.json also holds Windows-only
// fields; only webClientId is read. Falls back to the Web client Firebase registers in google-services.json (client_type 3).
@Suppress("UNCHECKED_CAST")
val googleWebClientId: String = run {
  val fromOauth = rootDir.resolve("../oauth.json").takeIf { it.isFile }?.let { f ->
    (groovy.json.JsonSlurper().parse(f, "UTF-8") as Map<String, Any?>)["webClientId"] as? String
  }
  fromOauth?.takeIf { it.isNotBlank() } ?: rootDir.resolve("../google-services.json").takeIf { it.isFile }?.let { f ->
    val clients = (groovy.json.JsonSlurper().parse(f, "UTF-8") as Map<String, Any?>)["client"] as List<Map<String, Any?>>
    clients.flatMap { c -> (c["oauth_client"] as? List<Map<String, Any?>>).orEmpty() }
      .firstOrNull { (it["client_type"] as? Number)?.toInt() == 3 }?.get("client_id") as? String
  } ?: ""
}

android {
  namespace = "app.ladder"
  compileSdk = 37
  defaultConfig {
    applicationId = "app.ladder"
    minSdk = 29
    targetSdk = 36
    versionCode = 12
    versionName = "0.2.10"
    buildConfigField("String", "UPDATE_REPO", "\"win81134679-dot/ladder-0050\"")
    buildConfigField("String", "FIREBASE_PROJECT_ID", "\"${firebase.first}\"")
    buildConfigField("String", "FIREBASE_API_KEY", "\"${firebase.second}\"")
    buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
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
  // Engine vectors and the Arrow fixture are shared with the Python reference; tests load them from the classpath
  // because a non-ASCII path handed to the test JVM gets mangled.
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
    buildConfig = true
  }
  testOptions {
    unitTests.isIncludeAndroidResources = true
  }
}

androidComponents {
  beforeVariants { it.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true }
}

kotlin {
  jvmToolchain(17)
}

val shotsDir: File = layout.buildDirectory.dir("outputs/roborazzi").get().asFile
tasks.withType<Test>().configureEach { systemProperty("ladder.shots", shotsDir.absolutePath) }
tasks.withType<Test>().matching { it.name == "testDebugUnitTest" }.configureEach { outputs.dir(shotsDir) }
val copyReviewShots = tasks.register<Copy>("copyReviewShots") {
  from(shotsDir) { include("phone-*.png") }
  into(rootDir.resolve("../.impeccable/review"))
}
tasks.matching { it.name == "recordRoborazziDebug" }.configureEach { finalizedBy(copyReviewShots) }
tasks.withType<Test>().matching { it.name == "testReleaseUnitTest" }.configureEach { exclude("app/ladder/ui/**") }

dependencies {
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.material3)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.androidx.work.runtime)
  implementation(libs.androidx.credentials)
  implementation(libs.androidx.credentials.play.services.auth)
  implementation(libs.googleid)
  // play-services-auth (via credentials-play-services-auth) drags in fragment 1.0.0, which lint rejects for registerForActivityResult.
  implementation(libs.androidx.fragment)
  implementation("${libs.zstd.jni.get()}@aar")
  implementation(project(":watchlink"))
  implementation(libs.play.services.wearable)
  implementation(libs.kotlinx.coroutines.play.services)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.androidx.work.testing)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.robolectric)
  testImplementation(libs.roborazzi)
  testImplementation(libs.roborazzi.compose)
  // Unit tests run on the JVM, where the aar's native library is absent; the plain jar carries the desktop one.
  testImplementation(libs.zstd.jni)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
}
