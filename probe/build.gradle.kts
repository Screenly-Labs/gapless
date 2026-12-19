plugins {
    alias(libs.plugins.android.library)
    id("maven-publish")
    id("signing")
}

android {
    namespace = "io.screenly.labs.gapless.probe"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The test clips are read with openFd, which needs them stored uncompressed.
    androidResources {
        noCompress += "mp4"
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":library"))
    implementation(libs.androidx.webkit)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test> {
    useJUnitPlatform()
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])

                groupId    = project.properties["GROUP"].toString()
                artifactId = project.properties["PROBE_ARTIFACT"].toString()
                version    = project.properties["VERSION"].toString()

                pom {
                    name        = "Gapless probe"
                    description = "Measures what a device's video decoders, display and memory manage, and suggests a Gapless configuration for it."
                    url         = "https://github.com/Screenly-Labs/gapless"

                    licenses {
                        license {
                            name = "MIT License"
                            url  = "https://opensource.org/licenses/MIT"
                        }
                    }

                    developers {
                        developer {
                            id   = "514sid"
                            name = "514sid"
                        }
                        developer {
                            id           = "screenly"
                            name         = "Screenly"
                            organization = "Screenly"
                            url          = "https://github.com/Screenly-Labs"
                        }
                    }

                    scm {
                        connection          = "scm:git:git://github.com/Screenly-Labs/gapless.git"
                        developerConnection = "scm:git:ssh://github.com/Screenly-Labs/gapless.git"
                        url                 = "https://github.com/Screenly-Labs/gapless"
                    }
                }
            }
        }

        repositories {
            maven {
                name = "GitHubPackages"
                url  = uri("https://maven.pkg.github.com/Screenly-Labs/gapless")
                credentials {
                    username = System.getenv("GITHUB_ACTOR")
                    password = System.getenv("GITHUB_TOKEN")
                }
            }
            maven {
                name = "CentralPortalBundle"
                // One bundle for both artifacts, uploaded together.
                url  = uri(rootProject.layout.buildDirectory.dir("central-bundle").get().asFile)
            }
        }
    }

    signing {
        val key      = System.getenv("GPG_SIGNING_KEY")
        val password = System.getenv("GPG_SIGNING_PASSWORD")
        if (!key.isNullOrBlank() && !password.isNullOrBlank()) {
            useInMemoryPgpKeys(key, password)
            sign(publishing.publications["release"])
        }
    }
}
