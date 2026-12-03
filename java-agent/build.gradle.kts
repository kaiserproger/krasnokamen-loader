plugins {
    java
}

val clientJarPath = providers.environmentVariable("KRASNOKAMEN_CLIENT_JAR")
    .orElse(providers.gradleProperty("krasnokamen.clientJar"))
    .orElse(rootProject.file("../solaris/.analysis/client-automation/versions/26.3/client.jar").absolutePath)
val clientJar = file(clientJarPath.get())
val testClientJar = providers.gradleProperty("krasnokamen.testClientJar").orElse(clientJarPath)

dependencies {
    implementation("org.ow2.asm:asm:9.9")
    implementation(project(":bridge-core"))
    implementation("org.ow2.asm:asm:9.9")
    compileOnly(files(clientJar))
    compileOnly("com.mojang:brigadier:1.3.10")
    compileOnly("com.mojang:datafixerupper:9.0.19")
    compileOnly("io.netty:netty-buffer:4.2.7.Final")
    compileOnly("io.netty:netty-transport:4.2.7.Final")
    compileOnly("it.unimi.dsi:fastutil:8.5.18")
    compileOnly("org.jspecify:jspecify:1.0.0")
    testRuntimeOnly(files(file(testClientJar.get())))
    testCompileOnly(files(clientJar))
    testCompileOnly("io.netty:netty-buffer:4.2.7.Final")
    testImplementation("com.google.code.gson:gson:2.11.0")
    testRuntimeOnly("com.mojang:logging:1.7.12")
    testRuntimeOnly("com.mojang:authlib:${providers.gradleProperty("krasnokamen.testAuthlibVersion").getOrElse("10.0.77")}")
    testImplementation("com.mojang:brigadier:1.3.10")
    testImplementation("com.mojang:datafixerupper:9.0.19")
    testRuntimeOnly("io.netty:netty-all:4.2.7.Final")
    testImplementation("it.unimi.dsi:fastutil:8.5.18")
    testRuntimeOnly("org.joml:joml:1.10.8")
    testRuntimeOnly("org.apache.commons:commons-lang3:3.20.0")
    testRuntimeOnly("com.mojang:jtracy:1.14.38")
    testImplementation("org.jspecify:jspecify:1.0.0")
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.10.2")
    testImplementation("org.mockito:mockito-core:5.20.0")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.2")
}

tasks.jar {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Premain-Class" to "dev.krasnokamen.agent.javaagent.KrasnokamenClientAgent",
            "Agent-Class" to "dev.krasnokamen.agent.javaagent.KrasnokamenClientAgent",
            "Can-Redefine-Classes" to "false",
            "Can-Retransform-Classes" to "false"
        )
    }
    from({
        configurations.runtimeClasspath.get().map { dependency ->
            if (dependency.isDirectory) dependency else zipTree(dependency)
        }
    })
}
