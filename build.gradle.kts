plugins {
    id("java")
    id("application")
}

group = "com.imzdong"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.21.10"))
    implementation(platform("io.opentelemetry:opentelemetry-bom:1.69.1"))
    implementation("com.anthropic:anthropic-java:3.26.0")

    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass = "com.imzdong.agent.AgentLoop"
}

// REPL 模式需要把终端输入透传给 Java 进程，否则 readLine() 立即返回 null
tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}

// 每节课一个独立入口：如 ./gradlew runS02 / ./gradlew runS03
tasks.register<JavaExec>("runS02") {
    group = "application"
    description = "Run s02: Tool Use"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.imzdong.agent.S02ToolUse")
    standardInput = System.`in`
}

tasks.register<JavaExec>("runS03") {
    group = "application"
    description = "Run s03: Permission System"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.imzdong.agent.S03Permission")
    standardInput = System.`in`
}

tasks.register<JavaExec>("runS04") {
    group = "application"
    description = "Run s04: Hooks"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.imzdong.agent.S04Hooks")
    standardInput = System.`in`
}

tasks.register<JavaExec>("runS05") {
    group = "application"
    description = "Run s05: TodoWrite"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.imzdong.agent.S05TodoWrite")
    standardInput = System.`in`
}

tasks.register<JavaExec>("runS06") {
    group = "application"
    description = "Run s06: Subagent"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.imzdong.agent.S06Subagent")
    standardInput = System.`in`
}

tasks.register<JavaExec>("runS07") {
    group = "application"
    description = "Run s07: Skill Loading"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.imzdong.agent.S07SkillLoading")
    standardInput = System.`in`
}

tasks.register<JavaExec>("runS08") {
    group = "application"
    description = "Run s08: Context Compact"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.imzdong.agent.S08ContextCompact")
    standardInput = System.`in`
}

tasks.test {
    useJUnitPlatform()
}