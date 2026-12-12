plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "com.codefish"
version = "2.3.1"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

val golandHome = providers.gradleProperty("golandHome").getOrElse("/Applications/GoLand.app")

dependencies {
    implementation("com.twelvemonkeys.imageio:imageio-webp:3.15.3")
    intellijPlatform {
        local(golandHome)
        bundledPlugin("com.intellij.modules.jcef")
        pluginVerifier()
    }
}

kotlin {
    jvmToolchain(25)
}

intellijPlatform {
    pluginVerification {
        ides { local(golandHome) }
    }
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "262"
            untilBuild = provider { null }
        }
    }
}

tasks.verifyPlugin {
    jvmArgs("-Dplugin.verifier.home.dir=${layout.buildDirectory.dir("plugin-verifier-cache").get().asFile}")
}

val frontend = layout.projectDirectory.dir("frontend")
val frontendDist = layout.buildDirectory.dir("frontend")

val installFrontend = tasks.register<Exec>("installFrontend") {
    workingDir(frontend)
    commandLine("npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund")
    inputs.files(frontend.file("package.json"), frontend.file("package-lock.json"))
    outputs.dir(frontend.dir("node_modules"))
}

val buildFrontend = tasks.register<Exec>("buildFrontend") {
    dependsOn(installFrontend)
    workingDir(frontend)
    commandLine("npm", "run", "build", "--", "--outDir", frontendDist.get().asFile.absolutePath, "--emptyOutDir")
    inputs.files(frontend.file("index.html"), frontend.file("package.json"), frontend.file("package-lock.json"))
    inputs.dir(frontend.dir("src"))
    inputs.file("src/main/resources/icons/claude.svg")
    outputs.dir(frontendDist)
}

val typecheckFrontend = tasks.register<Exec>("typecheckFrontend") {
    dependsOn(installFrontend)
    workingDir(frontend)
    commandLine("npm", "run", "typecheck")
}

tasks.processResources {
    dependsOn(buildFrontend)
    from(frontendDist) { into("reader-ui") }
}

tasks.check { dependsOn(typecheckFrontend) }

// 沿用 MCP 自己的 Go 版本，单独构建插件时不要求安装 Go。
val buildMcp = tasks.register<Exec>("buildMcp") {
    workingDir("mcp")
    val binary = layout.buildDirectory.file("mcp/xiaohongshu-mcp").get().asFile
    inputs.files(fileTree("mcp") { include("**/*.go", "go.mod", "go.sum", "browser/browser_version.txt") })
    outputs.file(binary)
    commandLine(providers.gradleProperty("goExecutable").getOrElse("go"), "build", "-o", binary.absolutePath, ".")
}

// 一次构建同一版本的插件和本机服务。
tasks.register("buildCodeFish") {
    dependsOn("buildPlugin", buildMcp)
}
