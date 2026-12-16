plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core"))
    implementation("org.java-websocket:Java-WebSocket:1.6.0")
    implementation("com.squareup.okio:okio:3.12.0")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    implementation("org.purejava:tweetnacl-java:1.1.2")
    testImplementation(kotlin("test-junit"))
}
