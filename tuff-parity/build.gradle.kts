plugins {
    `java-library`
}

// test-support only: this module never ships. it is on the test classpath of the modules that own a
// parity gate (the server today, the map/tracking/block-entity work later) and is never a runtime
// dependency of anything, so it must stay free of server state and of anything that needs a world.
dependencies {
    // jspecify nullness annotations, same flavour the rest of the repo uses (@NullMarked packages)
    api("org.jspecify:jspecify:1.0.0")

    // the root build adds an unversioned junit-platform-launcher to every subproject, so this module
    // needs a BOM to pin it
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to "Tuff Parity",
            "Implementation-Version" to project.version,
        )
    }
}
