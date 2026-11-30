// Phone and watch both read and write WatchSummary; one definition here keeps the two from parsing fields differently.
plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  api(libs.kotlinx.serialization.json)
}
