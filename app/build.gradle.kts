plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
}

fun pinnedRevision(path: String, expected: String): String {
    val actual = providers.exec {
        commandLine("git", "--no-replace-objects", "-C", rootProject.file(path), "rev-parse", "HEAD")
    }.standardOutput.asText.get().trim()
    check(actual == expected) { "Expected $path at $expected; see tools/sources.py" }
    return expected.take(12)
}
val flClashRevision = pinnedRevision("FlClash", "dc3f620159197a3bfeb99f6d70185266d314de42")
val concordRevision = pinnedRevision("FlClash/concord", "1a5fa60285bc2a864a5cd539c55a81f13b31eba0")
abstract class BuildCore : Exec() {
    @get:OutputDirectory abstract val libraries: DirectoryProperty
    @get:Inject abstract val files: FileSystemOperations

    init {
        // A shell used for native tests can also launch Gradle. Never turn
        // an Android build into a successful host-only build with stale .so's.
        environment("TEST_NATIVE", "0")
        environment("HOST_JNI", "0")
        environment("GOFLAGS", "")
        environment("GOENV", "off")
        environment("GOWORK", "off")
    }

    fun publish(source: File, vararg names: String) {
        val paths = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            .flatMap { abi -> names.map { "$abi/$it" } }
        paths.forEach { path ->
            val input = source.resolve(path)
            check(input.isFile && input.length() > 0 && input.canonicalFile == input) {
                "Missing or invalid Android library $path"
            }
        }
        files.sync {
            from(source) { include(paths) }
            into(libraries)
        }
    }
}

abstract class LicenseAssets : Sync() {
    @get:OutputDirectory abstract val assets: DirectoryProperty
}

// External Go and Cargo invocations do not inherit Gradle's offline policy.
if (gradle.startParameter.isOffline) {
    tasks.withType<BuildCore>().configureEach {
        environment("GOPROXY", "off")
        environment("GONOPROXY", "none")
        environment("GOTOOLCHAIN", "local")
        environment("CARGO_NET_OFFLINE", "true")
    }
}

val bundleNotices = tasks.register<LicenseAssets>("bundleNotices") {
    into(assets)
    for ((component, source) in mapOf("Kakushi" to ".",
        "Concord" to "FlClash/concord", "Kakusu" to "concord-build/kakusu", "FlClash" to "FlClash")) {
        val names = when (component) {
            "Kakushi" -> listOf("LICENSE", "NOTICE.md", "docs/dependency-notices.json")
            "Concord", "Kakusu" -> listOf("LICENSE", "THIRD_PARTY_NOTICES.md")
            else -> listOf("LICENSE")
        }
        for (name in names) {
            val notice = rootProject.file(source).resolve(name)
            inputs.file(notice)
            doFirst {
                check(notice.isFile && notice.readText().isNotBlank()) { "Missing $component $name" }
            }
            from(notice) { into("licenses/$component") }
        }
    }
}

val profileOutput = layout.buildDirectory.dir("profile/lib")
val routeOutput = layout.buildDirectory.dir("route/lib")
val compileRouteHost = tasks.register<BuildCore>("compileRouteHost") {
    workingDir(rootProject.projectDir)
    inputs.files(rootProject.file("native/route_host.c"), rootProject.file("concord-build/route.sh"))
    environment("ANDROID_HOME", androidComponents.sdkComponents.sdkDirectory.get().asFile)
    commandLine("bash", "concord-build/route.sh", routeOutput.get().asFile)
    doLast { publish(routeOutput.get().asFile, "libroute.so") }
}

val compileProfile = tasks.register<BuildCore>("compileProfile") {
    workingDir(rootProject.projectDir)
    inputs.dir(rootProject.file("profile"))
    inputs.file(rootProject.file("concord-build/verify.py"))
    environment("ANDROID_HOME", androidComponents.sdkComponents.sdkDirectory.get().asFile)
    commandLine("bash", "profile/build.sh", profileOutput.get().asFile)
    doLast { publish(profileOutput.get().asFile, "libprofile.so") }
}

fun registerEngine(engine: String, fork: Boolean) = tasks.register<BuildCore>("compile$engine") {
    val output = project.layout.buildDirectory.dir(engine.lowercase())
    workingDir(rootProject.projectDir)
    inputs.files(rootProject.fileTree("concord-build") { include("*.py", "*.sh", "*.rs") })
    inputs.file(rootProject.file("native/platform_dns_android.c"))
    inputs.file(rootProject.file("tools/sources.py"))
    inputs.file(rootProject.file("tools/kakusu_input.py"))
    if (fork) inputs.dir(rootProject.file("concord-build/kakusu"))
    // Concord stages pinned Git objects, never local upstream edits.
    inputs.property("bridgeRevision", flClashRevision)
    inputs.property("revision", concordRevision)
    inputs.property("cargoTarget", providers.environmentVariable("KAKUSHI_${engine.uppercase()}_TARGET").orElse(""))
    environment("ANDROID_HOME", androidComponents.sdkComponents.sdkDirectory.get().asFile)
    commandLine("bash", "concord-build/build.sh", output.get().asFile)
    if (fork) args("--kakusu")
    // The Rust build tree also contains intermediate shared objects. Expose
    // only the verified libraries as variant inputs.
    doLast {
        val lib = output.get().dir("lib").asFile
        // Both cores use the very same tsnet ABI and Go sources. A service
        // process runs exactly one of them; package the companion only once.
        if (fork) publish(lib, "libkakusu.so", "libkakusu_jni.so")
        else publish(lib, "libconcord.so", "libcore_jni.so", "libconcord_tsnet.so")
    }
}
val compileConcord = registerEngine("Concord", false)
val compileKakusu = registerEngine("Kakusu", true)

android {
    namespace = "app.yoshisumi.kakushi"
    androidResources.localeFilters += setOf("en", "ja", "ja-rJP", "ko", "ko-rKR", "ru", "vi", "zh", "zh-rTW")
    // Switching the in-app language must also work on an offline device.
    bundle.language.enableSplit = false
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "app.yoshisumi.kakushi"
        minSdk = 24
        targetSdk = 37
        versionCode = 34
        versionName = "0.9.0-alpha-r1"
        buildConfigField("String", "CONCORD_REVISION", "\"$concordRevision\"")
        buildConfigField("String", "KAKUSU_VERSION", "\"0.1.0-alpha-r1\"")
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "performance.pro")
        }
        // Measure the same R8 code under an upgrade-compatible local signature.
        // Never use the debug keystore to sign a public release.
        create("performance") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    packaging.jniLibs {
        useLegacyPackaging = false
        keepDebugSymbols += setOf("**/libprofile.so", "**/libconcord*.so", "**/libcore_jni.so", "**/libkakusu*.so")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(bundleNotices, LicenseAssets::assets)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(compileRouteHost, BuildCore::libraries)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(compileProfile, BuildCore::libraries)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(compileConcord, BuildCore::libraries)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(compileKakusu, BuildCore::libraries)
}

tasks.withType<Test>().configureEach {
    val catalog = rootProject.file("docs/dependency-notices.json")
    inputs.file(catalog)
    systemProperty("kakushi.noticeCatalog", catalog.absolutePath)
    // Opt-in Linux integration tests stay outside Android packaging.
    val profile = providers.environmentVariable("KAKUSHI_HOST_JNI").orNull
    val concord = providers.environmentVariable("KAKUSHI_CONCORD_JNI").orNull
    profile?.let { inputs.file(file("$it/libprofile.so")) }
    concord?.let { path ->
        for (lib in listOf("concord", "core_jni", "test_packets"))
            inputs.file(file("$path/lib$lib.so"))
        if (file("$path/libkakusu.so").exists()) {
            inputs.files(file("$path/libkakusu.so"), file("$path/libkakusu_jni.so"))
            environment("KAKUSHI_TEST_DUAL", "1")
        }
        // The offline adapter uses dlopen, not Java's library lookup.
        environment("LD_LIBRARY_PATH", path)
    }
    val jni = listOfNotNull(profile, concord).distinct()
    if (jni.isNotEmpty()) {
        systemProperty("java.library.path", jni.joinToString(File.pathSeparator))
    }
    providers.environmentVariable("KAKUSHI_CONCORD_CHECK").orNull?.let { inputs.file(file(it)) }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.navigationevent:navigationevent-compose:1.2.0")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.tv:tv-material:1.1.0")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("com.google.zxing:core:3.5.4")
    constraints {
        implementation("androidx.fragment:fragment:1.9.1")
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260522")
}
