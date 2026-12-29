dependencies {
    api(project(":dnq"))
    testImplementation(project(":dnq-utils"))
    testImplementation(project(":dnq-entity-store"))
    testImplementation(project(":dnq-transient-store"))
    testImplementation(project(":dnq-open-api"))
    testImplementation(project(":dnq-xodus-open-api"))

    // original xodus dependencies needed only for the process of data migration from Xodus to YouTrackDB
    implementation("org.jetbrains.xodus:xodus-entity-store:3.1-dev-shaded")
    implementation("org.jetbrains.xodus:xodus-environment:3.1-dev-shaded")
    implementation("org.jetbrains.xodus:xodus-utils:3.1-dev-shaded")
    implementation("org.jetbrains.xodus:xodus-openAPI:3.1-dev-shaded")

    testImplementation(project(":dnq-utils", "testArtifacts"))
    testImplementation(project(":dnq-query", "testArtifacts"))
    testImplementation(project(":dnq-entity-store", "testArtifacts"))
    testImplementation(kotlin("test"))
}