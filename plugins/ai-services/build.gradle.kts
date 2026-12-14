plugins {
    id("buildsrc.convention.kotlin-jvm")
    alias(libs.plugins.kotlinPluginSerialization)
    alias(libs.plugins.shadow)
}

dependencies {
    implementation(project(":api"))
    implementation(project(":plugins:common"))

    implementation(libs.kotlinxSerialization)

    testImplementation(kotlin("test"))
    testImplementation(testFixtures(project(":plugins:common")))
}

tasks.shadowJar {
    exclude("com/github/ahatem/qtranslate/api/**")
    archiveBaseName.set("ai-services-plugin")
    archiveClassifier.set("")
    archiveVersion.set("")
}
