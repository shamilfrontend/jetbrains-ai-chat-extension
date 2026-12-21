import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    java
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "ru.transitcard.aichat"

// Версия плагина берётся из ближайшего git-тега вида vX.Y.Z (например, v0.1.11 -> 0.1.11).
// Тег создаётся вручную перед сборкой: git tag v0.1.11
fun pluginVersionFromGitTag(): String {
    val fallback = "0.0.0-dev"
    return try {
        val process = ProcessBuilder("git", "describe", "--tags", "--abbrev=0", "--match", "v*")
            .directory(rootDir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        val exitCode = process.waitFor()
        val version = output.removePrefix("v")
        if (exitCode == 0 && Regex("""^\d+\.\d+\.\d+$""").matches(version)) version else fallback
    } catch (e: Exception) {
        fallback
    }
}

val pluginVersion: String = pluginVersionFromGitTag()
version = pluginVersion

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
        freeCompilerArgs.add("-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi")
    }
}

repositories {
    maven("https://maven.aliyun.com/repository/central")
    maven("https://maven.aliyun.com/repository/google")
    mavenCentral()
    intellijPlatform {
        localPlatformArtifacts()
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        local("/Applications/WebStorm.app")
        bundledPlugin("com.intellij.modules.jcef")
    }

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-io-core:0.9.1")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    // Coroutines and Ktor come from the IDE (2026.2: coroutines 1.10.2, Ktor 3.4.1).
    // Pin kotlin-sdk to 0.12.0: 0.13+ is built against coroutines 1.11 and calls
    // SendChannel.close$default on the interface, which 1.10.2-intellij does not have.
    implementation("io.modelcontextprotocol:kotlin-sdk-client:0.12.0") {
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
        // 0.4.0 из SDK перекрывает библиотеку IDE (PersistentMap.putting) и ломает тестовую платформу.
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-collections-immutable")
        exclude(group = "io.ktor")
    }

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    buildSearchableOptions = false
    instrumentCode = false
    pluginVerification {
        ides {
            // Проверка совместимости с установленной локальной IDE (262.x).
            local("/Applications/WebStorm.app")
        }
    }

    pluginConfiguration {
        name = "AI Chat"
        version = pluginVersion
        ideaVersion {
            sinceBuild = "262"
        }
    }
}

val webviewDir = layout.projectDirectory.dir("webview")

val buildWebview by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds the Vue webview bundle into src/main/resources/webview"
    workingDir(webviewDir)
    inputs.dir(webviewDir.dir("src"))
    inputs.files(
        webviewDir.file("index.html"),
        webviewDir.file("package.json"),
        webviewDir.file("package-lock.json"),
        webviewDir.file("vite.config.ts"),
        webviewDir.file("tsconfig.json"),
    )
    outputs.dir(layout.projectDirectory.dir("src/main/resources/webview"))
    commandLine("npm", "run", "build")
}

tasks {
    processResources {
        dependsOn(buildWebview)
    }

    test {
        useJUnit()
        // Любая проверка после правок должна оставлять свежий ZIP в build/distributions.
        finalizedBy(buildPlugin)
    }

    // `./gradlew build` / `assemble` тоже пересобирает архив плагина, а не только jar.
    named("assemble") {
        dependsOn(buildPlugin)
    }
}
