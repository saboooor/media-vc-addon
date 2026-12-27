import org.gradle.kotlin.dsl.withType
import xyz.jpenilla.runpaper.task.RunServer
import java.net.URI
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.runpaper)
    alias(libs.plugins.pluginyml)
    alias(libs.plugins.crowdin)
    id("su.plo.voice.plugin.relocate-kotlin")
    id("su.plo.voice.plugin.java-templates")
    `maven-publish`
}

base.archivesName = rootProject.name

dependencies {
    api(libs.pv)
    api(libs.pv.lavaplayer)

    shadow(project(":core")) { isTransitive = false }
    shadow(project(":nms:1.19.4", "shadow")) { isTransitive = false }
    shadow(project(":nms:1.20.6", "shadow")) { isTransitive = false }
    shadow(project(":nms:1.21", "shadow")) { isTransitive = false }
    shadow(project(":nms:1.21.3", "shadow")) { isTransitive = false }
    shadow(project(":nms:1.21.5", "shadow")) { isTransitive = false }
    shadow(project(":nms:26.3", "shadow")) { isTransitive = false }
    shadow(project(":nms:26.4", "shadow")) { isTransitive = false }
    compileOnly(libs.paper.v11904)

    shadow(platform(libs.koin.bom)) {
        exclude("org.jetbrains.kotlin")
    }
    shadow(libs.koin.core) {
        exclude("org.jetbrains.kotlin")
    }
    shadow(libs.reflectionremapper)
}

crowdin {
    url = URI.create("https://github.com/plasmoapp/plasmo-voice-crowdin/archive/refs/heads/addons.zip").toURL()
    sourceFileName = "server/discs.toml"
    resourceDir = "discs/languages"
    createList = true
}

tasks {
    jar {
        archiveClassifier.set("dev")
    }

    processResources {
        filteringCharset = Charsets.UTF_8.name() // We want UTF-8 for everything
    }

    shadowJar {
        configurations = listOf(project.configurations.shadow.get())

        mustRunAfter(jar)

        archiveBaseName.set(rootProject.name)
        archiveClassifier.set("")
        archiveAppendix.set("")

        manifest.attributes("paperweight-mappings-namespace" to "mojang")

        // Validate against compiler output, so an incomplete core jar cannot pass packaging.
        doLast {
            val classes = project(":core").extensions
                .getByType<org.gradle.api.tasks.SourceSetContainer>()["main"].output.classesDirs
            val required = classes.asFileTree.matching {
                include("su/plo/voice/discs/**/*.class", "ca/saboor/discs/**/*.class")
            }.files.map { file ->
                val root = classes.files.first { file.toPath().startsWith(it.toPath()) }
                file.relativeTo(root).invariantSeparatorsPath
            }.toSet()
            val essentialClasses = setOf(
                "ca/saboor/discs/audio/sonic/Sonic.class",
                "su/plo/voice/discs/utils/DiscEjectCause.class",
                "ca/saboor/discs/command/subcommand/PlaylistCommand\$Pending.class",
                "ca/saboor/discs/command/subcommand/PlaylistCommand\$QueueItem.class",
                "ca/saboor/discs/command/subcommand/PlaylistCommand\$QueueView.class",
                "ca/saboor/discs/command/subcommand/PlaylistCommand\$QueueState.class",
                "ca/saboor/discs/playlist/CatalogPlaylistClient.class",
                "ca/saboor/discs/playlist/PublicPlaylistClient.class",
            )
            check(required.containsAll(essentialClasses)) {
                "Core compiler output is incomplete: ${essentialClasses - required}. Run ./gradlew clean build."
            }
            ZipFile(archiveFile.get().asFile).use { zip ->
                val missing = required.filter { zip.getEntry(it) == null }
                check(missing.isEmpty()) {
                    "Plugin jar is missing core classes: ${missing.take(10)}. Run ./gradlew clean build."
                }
            }
        }

        listOf(
            "co.touchlab",
            "org.koin",
            "xyz.jpenilla",
            "net.fabricmc",
        ).forEach {
            relocate(it, "${project.group}.libraries.$it")
        }
    }

    withType<RunServer>().configureEach {
        javaLauncher = project.javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(25)
        }
        minecraftVersion("26.4")
        systemProperty("plasmovoice.alpha.disableversioncheck", "true")

        downloadPlugins {
            modrinth("plasmo-voice", "spigot-${libs.versions.pv.asProvider().get()}")
            modrinth("vc-addon-lavaplayer-lib", libs.versions.pv.lavaplayer.get())
            modrinth("packetevents", "${libs.versions.packet.events.get()}+spigot")
        }
    }

    build {
        dependsOn(shadowJar)
    }

    java {
        // 2.1.6 Plasmo Voice requires 17+ java
        toolchain.languageVersion.set(JavaLanguageVersion.of(17))
        withSourcesJar()
    }

    named<Jar>("sourcesJar") {
        from(project(":core").layout.projectDirectory.dir("src/main/kotlin"))
    }
}

shadow {
    addShadowVariantIntoJavaComponent = false
}

listOf("apiElements", "runtimeElements").forEach { configurationName ->
    configurations[configurationName].outgoing {
        artifacts.clear()
        artifact(tasks.shadowJar)
    }
}

configure<PublishingExtension> {
    publications.create<MavenPublication>("paper") {
        groupId = "su.plo.voice.addon"
        artifactId = "discs-paper"

        from(components["java"])
    }

    repositories {
        if (version.toString().contains("SNAPSHOT")) {
            maven("https://repo.plasmoverse.com/snapshots") {
                name = "PlasmoVerseSnapshots"

                credentials {
                    username = System.getenv("MAVEN_USERNAME")
                    password = System.getenv("MAVEN_PASSWORD")
                }
            }
        } else {
            maven("https://repo.plasmoverse.com/releases") {
                name = "PlasmoVerseReleases"

                credentials {
                    username = System.getenv("MAVEN_USERNAME")
                    password = System.getenv("MAVEN_PASSWORD")
                }
            }
        }
    }
}

bukkit {
    load = net.minecrell.pluginyml.bukkit.BukkitPluginDescription.PluginLoadOrder.STARTUP
    main = "${group}.DiscsPlugin"
    name = rootProject.name
    apiVersion = "1.16"
    authors = listOf("KPidS", "Apehum")

    depend = listOf("packetevents", "vc-addon-lavaplayer-lib")
    softDepend = listOf("PlasmoVoice", "voicechat", "voice-bridge")

    foliaSupported = true

    commands {
        register("disc") {}
    }
}

runPaper.folia.registerTask {
    minecraftVersion("26.2")
    runDirectory = project.layout.projectDirectory.dir("run-folia")
}
