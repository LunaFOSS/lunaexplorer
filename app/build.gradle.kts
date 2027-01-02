plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val releaseSigningVariables = listOf(
    "LUNA_KEYSTORE_FILE", "LUNA_KEYSTORE_PASSWORD", "LUNA_KEY_ALIAS", "LUNA_KEY_PASSWORD",
)
val releaseSigningValues = releaseSigningVariables.associateWith { providers.environmentVariable(it).orNull }
val hasReleaseSigning = releaseSigningValues.values.any { it != null }
require(!hasReleaseSigning || releaseSigningValues.values.all { !it.isNullOrEmpty() }) {
    "Release signing requires all four environment variables: ${releaseSigningVariables.joinToString()}."
}
val signReleaseWithDebugKey = providers.gradleProperty("signReleaseWithDebugKey").orNull?.let {
    requireNotNull(it.toBooleanStrictOrNull()) { "signReleaseWithDebugKey must be true or false." }
} ?: false
require(!hasReleaseSigning || !signReleaseWithDebugKey) {
    "Choose either release signing credentials or signReleaseWithDebugKey, not both."
}

android {
    namespace = "com.lunaexplorer.app"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    ndkVersion = "30.0.16248370"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    defaultConfig {
        applicationId = "com.lunaexplorer.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 37
        versionName = "1.25.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        externalNativeBuild.cmake {
            arguments += "-DLUNA_ASS_SOURCE_CACHE=${layout.buildDirectory.dir("ass-sources").get().asFile.absolutePath}"
            arguments += "-DLUNA_MEDIA_SOURCE_CACHE=${layout.buildDirectory.dir("media-sources").get().asFile.absolutePath}"
        }
    }
    buildFeatures { compose = true; aidl = true }
    // The terminal renderer uses Luna's existing PTY.
    packaging.jniLibs.excludes += "**/libtermux.so"
    // All three Bouncy Castle artifacts carry the same license.
    packaging.resources.pickFirsts += "META-INF/LICENSE.md"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    if (hasReleaseSigning) {
        signingConfigs.create("release") {
            storeFile = rootProject.file(requireNotNull(releaseSigningValues["LUNA_KEYSTORE_FILE"]))
            storePassword = releaseSigningValues["LUNA_KEYSTORE_PASSWORD"]
            keyAlias = releaseSigningValues["LUNA_KEY_ALIAS"]
            keyPassword = releaseSigningValues["LUNA_KEY_PASSWORD"]
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = when {
                hasReleaseSigning -> signingConfigs.getByName("release")
                signReleaseWithDebugKey -> signingConfigs.getByName("debug")
                else -> null
            }
        }
    }
    lint { abortOnError = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
    sourceSets {
        getByName("test").kotlin.directories += "src/sharedTest/java"
        getByName("androidTest").kotlin.directories += "src/sharedTest/java"
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
composeCompiler {
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("compose-stability.conf"))
    reportsDestination = layout.buildDirectory.dir("compose-reports")
    metricsDestination = layout.buildDirectory.dir("compose-reports")
}

dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.emoji2:emoji2:1.7.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("com.github.termux.termux-app:terminal-view:v0.118.3")
    implementation("com.artifex.mupdf:fitz:1.28.5")
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    implementation("androidx.lifecycle:lifecycle-process:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.hierynomus:smbj:0.15.0")
    implementation("commons-net:commons-net:3.13.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.hierynomus:sshj:0.50.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.87")
    implementation("org.cryptomator:cryptolib:2.4.0")
    implementation("com.google.guava:guava:33.8.0-android")
    // LunaSlf4jProvider suppresses raw SMBJ messages.
    implementation("org.slf4j:slf4j-api:2.0.20")
    // SMB share enumeration (srvsvc over DCE/RPC).
    implementation("com.rapid7.client:dcerpc:0.12.13")
    // B2 client. Core only: the published transport needs Apache HttpClient, which Android dropped.
    implementation("com.backblaze.b2:b2-sdk-core:6.5.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("androidx.biometric:biometric:1.1.0")
    // Biometric pulls an old Fragment that predates the Activity Result API.
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-ui:1.11.2")
    implementation("androidx.media3:media3-session:1.11.2")
    implementation("androidx.media3:media3-transformer:1.11.2")
    implementation("androidx.media3:media3-effect:1.11.2")
    implementation("dev.snipme:highlights:1.2.0")
    testImplementation("junit:junit:4.13.2")
    // Archive fixtures with non-UTF-8 filename encodings and Unicode extra fields.
    testImplementation("org.apache.commons:commons-compress:1.28.0")
    testImplementation(testFixtures(project(":core")))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("androidx.work:work-testing:2.12.0")
    testImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
if (System.getProperty("os.name").equals("Linux", ignoreCase = true)) {
    val sdk = androidComponents.sdkComponents.sdkDirectory.get().asFile
    val cmake = File(sdk, "cmake/3.22.1/bin/cmake")
    val hostDir = layout.buildDirectory.dir("native/vault-host").get().asFile
    val hostVault = tasks.register("buildHostVault") {
        inputs.dir("src/main/cpp")
        outputs.files(File(hostDir, "libluna_vault.so"), File(hostDir, "libvault_go.so"))
        val exec = project.objects.newInstance<HostNativeExec>()
        doLast {
            exec.ops.exec {
                environment("JAVA_HOME", System.getProperty("java.home"))
                commandLine(cmake, "-S", file("src/main/cpp"), "-B", hostDir, "-G", "Ninja",
                    "-DCMAKE_MAKE_PROGRAM=${File(cmake.parentFile, "ninja")}")
            }
            exec.ops.exec { commandLine(cmake, "--build", hostDir, "--target", "luna_vault") }
        }
    }
    tasks.withType<Test>().configureEach {
        dependsOn(hostVault)
        systemProperty("java.library.path", "$hostDir:${System.getProperty("java.library.path")}")
    }
}

interface HostNativeExec {
    @get:javax.inject.Inject
    val ops: org.gradle.process.ExecOperations
}

tasks.withType<Test>().configureEach {
    providers.environmentVariable("LUNA_ROBOLECTRIC_DIR").orNull?.let { root ->
        val sdks = File(root, "sdk")
        systemProperty("robolectric.dependency.dir", sdks.absolutePath)
        systemProperty("robolectric.offline", "true")
        inputs.files(sdks).withPropertyName("robolectricSdks").withPathSensitivity(PathSensitivity.RELATIVE)
    }
    // Vault unlocks run scrypt in the same worker as the retained Robolectric sandboxes.
    maxHeapSize = "1g"
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    jvmArgs("--enable-native-access=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED", "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED", "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED")
}

// JVM tests cannot detect entry points removed by R8.
val checkReleaseReflection = tasks.register("checkReleaseReflection") {
    group = "verification"
    description = "Checks release DEX constructors, callbacks and class names required by reflection."
    dependsOn("minifyReleaseWithR8")
    val dexDir = layout.buildDirectory.dir("intermediates/dex/release/minifyReleaseWithR8")
    val sdk: File = androidComponents.sdkComponents.sdkDirectory.get().asFile
    val buildTools = android.buildToolsVersion
    inputs.dir(dexDir)
    doLast {
        val executable = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "dexdump.exe" else "dexdump"
        val dexdump = File(sdk, "build-tools/$buildTools/$executable")
        require(dexdump.isFile) { "dexdump not found at $dexdump" }
        val required = listOf(
            "Lorg/cryptomator/cryptolib/common/MasterkeyFile;" to "()V",
            "Landroidx/work/impl/WorkDatabase_Impl;" to "()V",
            "Lcom/lunaexplorer/app/work/OperationWorker;" to "(Landroid/content/Context;Landroidx/work/WorkerParameters;)V",
            "Lcom/lunaexplorer/app/work/ProcedureScheduleWorker;" to "(Landroid/content/Context;Landroidx/work/WorkerParameters;)V",
            "Lcom/lunaexplorer/app/work/VaultTimeoutReceiver;" to "()V",
            "Lcom/lunaexplorer/app/work/TransferJobService;" to "()V",
            "Lokhttp3/internal/platform/PlatformInitializer;" to "()V",
            "Landroidx/work/WorkManagerInitializer;" to "()V",
            "Lcom/lunaexplorer/app/LunaApplication;" to "()V",
            "Lcom/lunaexplorer/app/MainActivity;" to "()V",
            "Lcom/lunaexplorer/app/RingtonePickerActivity;" to "()V",
            "Lcom/lunaexplorer/app/playback/PlaybackService;" to "()V",
            "Lcom/lunaexplorer/app/terminal/TerminalService;" to "()V",
            "Lcom/lunaexplorer/app/ui/TerminalWorkspaceModel;" to "(Landroid/app/Application;)V",
            "Lcom/lunaexplorer/app/storage/lunacrypt/LunaCryptNativeEntry;" to "(Ljava/lang/String;JZJ)V",
            "Lcom/lunaexplorer/app/storage/lunacrypt/LunaCryptNativeException;" to "(I)V",
            // MBassador (smbj's event bus) builds handler invocations reflectively.
            "Lnet/engio/mbassy/dispatch/ReflectiveHandlerInvocation;" to "(Lnet/engio/mbassy/subscription/SubscriptionContext;)V",
            // Instantiated by SLF4J from the slf4j.provider property.
            "Lcom/lunaexplorer/app/debug/LunaSlf4jProvider;" to "()V",
            // Shizuku builds the helper by reflection, with a Context where its version offers one.
            "Lcom/lunaexplorer/app/storage/shizuku/FileHelperService;" to "()V",
            "Lcom/lunaexplorer/app/storage/shizuku/FileHelperService;" to "(Landroid/content/Context;)V",
            "Lrikka/shizuku/ShizukuProvider;" to "()V",
            // Bouncy Castle builds algorithm mappings and implementations by registered class name.
            "Lorg/bouncycastle/jce/provider/BouncyCastleProvider;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/EdEC\$Mappings;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/RSA\$Mappings;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/DH\$Mappings;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/MLKEM\$Mappings;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/mlkem/MLKEMKeyFactorySpi\$MLKEM768;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/mlkem/MLKEMKeyPairGeneratorSpi\$MLKEM768;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/edec/KeyFactorySpi\$Ed25519;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/edec/KeyPairGeneratorSpi\$X25519;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/edec/SignatureSpi\$Ed25519;" to "()V",
            "Lorg/bouncycastle/jcajce/provider/asymmetric/edec/KeyAgreementSpi\$X25519;" to "()V",
        )
        val dexes = dexDir.get().asFile.listFiles { f -> f.extension == "dex" }.orEmpty()
        require(dexes.isNotEmpty()) { "No DEX files under $dexDir" }
        val dump = StringBuilder()
        dexes.forEach { dex ->
            val process = ProcessBuilder(dexdump.absolutePath, dex.absolutePath).redirectErrorStream(true).start()
            dump.append(process.inputStream.bufferedReader(Charsets.ISO_8859_1).readText())
            check(process.waitFor() == 0) { "dexdump failed for $dex" }
        }
        val text = dump.toString()
        fun classBody(cls: String): String {
            val at = text.indexOf("Class descriptor  : '$cls'")
            if (at < 0) return ""
            val end = text.indexOf("Class descriptor", at + 1).takeIf { it >= 0 } ?: text.length
            return text.substring(at, end)
        }
        fun hasMethod(cls: String, name: String, signature: String): Boolean =
            Regex("""name\s+: '${Regex.escape(name)}'\s+type\s+: '${Regex.escape(signature)}'""")
                .containsMatchIn(classBody(cls))
        val missing = required.filterNot { (cls, ctor) ->
            hasMethod(cls, "<init>", ctor)
        }
        require(missing.isEmpty()) {
            "Release DEX is missing reflectively-called constructors: $missing (check the keep rules)"
        }
        // Private smbj handlers the event bus calls to evict closed sessions and trees.
        val handlers = mapOf(
            "Lcom/hierynomus/smbj/session/Session;" to ("disconnectTree" to "(Lcom/hierynomus/smbj/event/TreeDisconnected;)V"),
            "Lcom/hierynomus/smbj/connection/Connection;" to ("sessionLogoff" to "(Lcom/hierynomus/smbj/event/SessionLoggedOff;)V"),
            "Lcom/hierynomus/smbj/SMBClient;" to ("connectionClosed" to "(Lcom/hierynomus/smbj/event/ConnectionClosed;)V"),
        )
        val missingHandlers = handlers.filterNot { (cls, method) ->
            hasMethod(cls, method.first, method.second)
        }
        require(missingHandlers.isEmpty()) {
            "Release DEX is missing smbj event handlers in ${missingHandlers.keys}; closed trees would stay cached"
        }
        val nativeMethods = mapOf(
            "open" to "([B[[BII)[I",
            "read" to "(II[BII)I",
            "write" to "(II[BII)I",
            "resize" to "(III)V",
            "cancel" to "(I)V",
            "terminate" to "(II)V",
            "awaitExit" to "(I)I",
            "reap" to "(I)V",
            "dispose" to "(II)V",
        )
        val missingNative = nativeMethods.filterNot { (name, signature) ->
            hasMethod("Lcom/lunaexplorer/app/terminal/NativePty;", name, signature)
        }
        require(missingNative.isEmpty()) {
            "Release DEX is missing local terminal JNI entry points: $missingNative"
        }
        val localVaultMethods = mapOf("directory" to "(I[B)I", "regularFile" to "(I[B)I",
            "renameExclusive" to "(I[BI[B)I", "close" to "(I)V")
        require(localVaultMethods.all { (name, sig) ->
            hasMethod("Lcom/lunaexplorer/app/storage/cryptomator/LocalVaultFd;", name, sig)
        }) { "Release DEX is missing Cryptomator JNI entry points" }
        val vaultMethods = mapOf(
            "mount" to "([B[BZ)J", "lock" to "(J)V", "knownRename" to "(J)Z", "stat" to "(J[B[J)J",
            "configContents" to "(J)[B", "configDigest" to "([B[B)J", "verifyPassword" to "(J[B)J",
            "openDirectory" to "(J[B)J", "readDirectory" to "(J[B)J", "create" to "(J[BZ)J", "remove" to "(J[BZ)J",
            "rename" to "(J[B[BZ)J", "open" to "(J[BZ[J)J", "transfer" to "(J[BIIJZ)J",
            "close" to "(JZ)J",
        )
        require(vaultMethods.all { (name, sig) ->
            hasMethod("Lcom/lunaexplorer/app/storage/gocryptfs/NativeVolume;", name, sig)
        }) { "Release DEX is missing gocryptfs JNI entry points" }
        val lunaCryptEntry = "Lcom/lunaexplorer/app/storage/lunacrypt/LunaCryptNativeEntry;"
        val lunaCryptMethods = mapOf(
            "create" to "(Ljava/lang/String;[BJIIJZIII)J", "open" to "(Ljava/lang/String;[BZ[B)J", "close" to "(J)V",
            "passwordConfig" to "(J)[B", "details" to "(J)[J",
            "namesEqual" to "(Ljava/lang/String;Ljava/lang/String;)Z", "stat" to "(JLjava/lang/String;)$lunaCryptEntry",
            "list" to "(JLjava/lang/String;)[$lunaCryptEntry", "mkdir" to "(JLjava/lang/String;)V",
            "addFile" to "(JLjava/lang/String;JLjava/io/InputStream;)V", "move" to "(JLjava/lang/String;Ljava/lang/String;)V",
            "remove" to "(JLjava/lang/String;)V", "availableBytes" to "(J)J", "openReader" to "(JLjava/lang/String;)J",
            "removeMany" to "(J[CIJ)V",
            "readerRead" to "(JJ[BII)I", "closeReader" to "(J)V", "publish" to "(JLjava/lang/String;JLjava/lang/String;J)V",
        )
        require(lunaCryptMethods.all { (name, sig) ->
            hasMethod("Lcom/lunaexplorer/app/storage/lunacrypt/NativeLunaCrypt;", name, sig)
        }) { "Release DEX is missing LunaCrypt JNI entry points" }
        require(hasMethod("Lcom/lunaexplorer/app/storage/lockbox/LockboxBridge;", "invoke",
            "(Ljava/lang/Object;JI[CJ[BLjava/io/InputStream;[BII)J")) { "Release DEX is missing the LunaLockbox bridge" }
        require(hasMethod("Lcom/lunaexplorer/app/storage/lockbox/LocalLockboxBridge;", "invoke",
            "(JILjava/lang/String;I[B[B[[B)J")) { "Release DEX is missing the local LunaLockbox bridge" }
        val lockboxMethods = mapOf(
            "exchange" to "(ILjava/lang/String;[B[BI)[[B",
            "emit" to "(Ljava/lang/String;J)V",
        )
        require(lockboxMethods.all { (name, sig) ->
            hasMethod("Lcom/lunaexplorer/app/storage/lockbox/NativeLockbox;", name, sig)
        }) { "Release DEX is missing LunaLockbox JNI entry points" }
        val assMethods = mapOf(
            "create" to "()J", "close" to "(J)V", "setHeader" to "(J[B)Z", "readScript" to "(J[B)Z",
            "addFont" to "(JLjava/lang/String;[B)V", "addEvent" to "(J[BJJ)V", "render" to "(JIIIIJZ[I)Z",
        )
        require(assMethods.all { (name, sig) -> hasMethod("Lcom/lunaexplorer/app/ui/LibassNative;", name, sig) }) {
            "Release DEX is missing ASS renderer JNI entry points"
        }
        val audioStreams = "Lcom/lunaexplorer/app/storage/AudioConversionStreams;"
        val audioCallbacks = mapOf("read" to "([BI)I", "write" to "([BI)V", "seekInput" to "(JI)J",
            "seekOutput" to "(JI)J", "ensureActive" to "()V")
        require(hasMethod("Lcom/lunaexplorer/app/storage/NativeAudio;", "encode", "(${audioStreams}I)I") &&
            audioCallbacks.all { (name, sig) -> hasMethod(audioStreams, name, sig) }) {
            "Release DEX is missing audio converter JNI entry points"
        }
        val documentMethods = listOf(
            Triple("Context", "initNative", "()I"),
            Triple("Context\$Log", "error", "(Ljava/lang/String;)V"),
            Triple("Context\$Log", "warning", "(Ljava/lang/String;)V"),
            Triple("Document", "layout", "(FFF)V"),
            Triple("SeekableInputStream", "read", "([B)I"),
            Triple("SeekableOutputStream", "write", "([BII)V"),
            Triple("SeekableOutputStream", "truncate", "()V"),
            Triple("SeekableStream", "seek", "(JI)J"),
            Triple("SeekableStream", "position", "()J"),
            Triple("Link", "getURI", "()Ljava/lang/String;"),
        )
        require(documentMethods.all { (cls, name, sig) -> hasMethod("Lcom/artifex/mupdf/fitz/$cls;", name, sig) }) {
            "Release DEX is missing MuPDF JNI entry points"
        }
        val pdfStreamCallbacks = listOf("PdfEditInput", "PdfEditOutput").flatMap { type ->
            listOf(Triple(type, "read", "([B)I"), Triple(type, "seek", "(JI)J"), Triple(type, "position", "()J"))
        } + listOf(Triple("PdfEditOutput", "write", "([BII)V"), Triple("PdfEditOutput", "truncate", "()V"),
            Triple("PdfEditQuietLog", "error", "(Ljava/lang/String;)V"), Triple("PdfEditQuietLog", "warning", "(Ljava/lang/String;)V"))
        require(pdfStreamCallbacks.all { (cls, name, sig) -> hasMethod("Lcom/lunaexplorer/app/storage/$cls;", name, sig) }) {
            "Release DEX is missing PDF editing JNI callbacks"
        }
        // Fitz 1.28.5 has missing, crashing, and ownership-unsafe JNI bindings.
        val unsafeFitzCalls = listOf(
            "PDFDocument;.setPageTreeCache:",
            "PDFAnnotation;.setRichDefaults:",
            "PDFAnnotation;.setLineCaptionOffset:",
            "PDFWidget;.incrementalChangesSinceSigning:",
            "PDFDocument;.wasPureXFA:",
            "PDFDocument;.addObject:",
            "PDFObject;.push:(Lcom/artifex/mupdf/fitz/PDFObject;)V",
            "Document;.openDocument:([BLjava/lang/String;Lcom/artifex/mupdf/fitz/Archive;)",
        )
        val unsafeInvocations = mutableSetOf<String>()
        dexes.forEach { dex ->
            val process = ProcessBuilder(dexdump.absolutePath, "-d", dex.absolutePath).redirectErrorStream(true).start()
            process.inputStream.bufferedReader(Charsets.ISO_8859_1).forEachLine { line ->
                if ("invoke-" in line && "Lcom/artifex/mupdf/fitz/" in line) {
                    unsafeFitzCalls.filterTo(unsafeInvocations) { it in line }
                }
            }
            check(process.waitFor() == 0) { "dexdump failed for $dex" }
        }
        require(unsafeInvocations.isEmpty()) { "Release invokes unsafe Fitz JNI methods: $unsafeInvocations" }
        val ocrBindings = listOf(
            Triple("tesseract/android/TessBaseAPI", "nativeClassInit", "()V"),
            Triple("tesseract/android/TessBaseAPI", "onProgressValues", "(IIIIIIIII)V"),
            Triple("tesseract/android/TessBaseAPI", "nativeInitParams", "(JLjava/lang/String;Ljava/lang/String;I[Ljava/lang/String;[Ljava/lang/String;)Z"),
            Triple("tesseract/android/TessBaseAPI", "nativeGetUTF8Text", "(J)Ljava/lang/String;"),
            Triple("tesseract/android/TessBaseAPI", "nativeStop", "(J)V"),
            Triple("tesseract/android/TessBaseAPI", "nativeGetResultIterator", "(J)J"),
            Triple("tesseract/android/ResultIterator", "nativeGetUTF8Text", "(JI)Ljava/lang/String;"),
            Triple("leptonica/android/ReadFile", "nativeReadBitmap", "(Landroid/graphics/Bitmap;)J"),
        )
        require(ocrBindings.all { (cls, name, sig) -> hasMethod("Lcom/googlecode/$cls;", name, sig) }) {
            "Release DEX is missing OCR JNI bindings"
        }
        val fields = mapOf(
            "Lorg/cryptomator/cryptolib/common/MasterkeyFile;" to "encMasterKey",
            // SevenZDictionaries fits 7z dictionaries to their content through this one.
            "Lorg/apache/commons/compress/archivers/sevenz/SevenZFile;" to "archive",
            // B2Json uses these field names as the JSON member names.
            "Lcom/backblaze/b2/client/structures/B2FileVersion;" to "fileName",
            "Lcom/backblaze/b2/client/structures/B2Bucket;" to "bucketName",
            "Lcom/backblaze/b2/client/structures/B2AccountAuthorization;" to "authorizationToken",
            "Lcom/backblaze/b2/client/structures/B2StartLargeFileRequest;" to "bucketId",
            "Lcom/backblaze/b2/client/structures/B2FinishLargeFileRequest;" to "partSha1Array",
            "Lcom/backblaze/b2/client/structures/B2UploadPartUrlResponse;" to "uploadUrl",
            "Lcom/backblaze/b2/client/structures/B2ErrorStructure;" to "code",
        )
        val missingFields = fields.filterNot { (cls, field) ->
            Regex("""name\s+: '${Regex.escape(field)}'""").containsMatchIn(classBody(cls).substringBefore("Direct methods"))
        }
        require(missingFields.isEmpty()) {
            "Release DEX is missing reflectively-read fields $missingFields (check the keep rules)"
        }
        // B2Bucket and B2StartLargeFileRequest name their constructor parameters only through
        // MethodParameters, which only the annotation dump shows.
        val annotations = StringBuilder()
        dexes.forEach { dex ->
            val process = ProcessBuilder(dexdump.absolutePath, "-a", dex.absolutePath).redirectErrorStream(true).start()
            annotations.append(process.inputStream.bufferedReader(Charsets.ISO_8859_1).readText())
            check(process.waitFor() == 0) { "dexdump -a failed for $dex" }
        }
        require(Regex("""Ldalvik/annotation/MethodParameters;.*"bucketName".*"fileLockConfiguration"""").containsMatchIn(annotations)) {
            "Release DEX has no parameter names for B2 SDK constructors; listing buckets and starting large uploads would fail"
        }
        // Library names used for readable SMB logs and SSHJ log suppression.
        val named = listOf(
            "Lcom/hierynomus/protocol/commons/concurrent/Promise;",
            "Lcom/hierynomus/smbj/transport/tcp/direct/DirectTcpTransport;",
            "Lnet/schmizz/sshj/transport/Decoder;",
            "Lcom/hierynomus/sshj/userauth/keyprovider/OpenSSHKeyV1KeyFile;",
        )
        val renamed = named.filterNot { text.contains("Class descriptor  : '$it'") }
        require(renamed.isEmpty()) {
            "Release DEX has renamed library classes $renamed; log names and suppression would fail"
        }
        require(classBody("Lorg/bouncycastle/openssl/PEMDecryptor;").isNotEmpty()) {
            "Release DEX is missing SSHJ's encrypted PEM availability check"
        }
        println("Release reflection check: ${required.size} constructors, ${handlers.size} event handlers, ${fields.size} fields and ${named.size} library class names present")
    }
}
// assembleRelease only exists once AGP has created the release variant.
androidComponents.onVariants(androidComponents.selector().withBuildType("release")) {
    project.afterEvaluate {
        tasks.named("assembleRelease") { dependsOn(checkReleaseReflection) }
    }
}
