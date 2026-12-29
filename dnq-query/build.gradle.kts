dependencies {
    implementation(project(":dnq-entity-store"))
    implementation(project(":dnq-utils"))
    api(project(":dnq-xodus-open-api"))
    implementation("com.github.penemue:keap:0.3.0")

    implementation("commons-io:commons-io:2.15.1")
    implementation(libs.slf4j.simple)

    testImplementation(project(":dnq-utils", "testArtifacts"))
    testImplementation(project(":dnq-entity-store", "testArtifacts"))
    testImplementation(libs.mockk)
    testImplementation(libs.truth)
    testImplementation(kotlin("test"))
}
val testArtifacts by configurations.creating

configurations {
    testArtifacts.extendsFrom(testRuntimeOnly.get())
}

tasks {
    val jarTest by creating(Jar::class) {
        archiveClassifier.set("test")
        from(sourceSets.test.get().output)
    }
    artifacts {
        add("testArtifacts", jarTest)
    }
}
