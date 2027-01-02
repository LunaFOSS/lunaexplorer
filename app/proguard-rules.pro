# R8 rules for reflective entry points and optional dependencies.

# Libraries' Android logs can otherwise be included in system diagnostics.
-maximumremovedandroidloglevel 7

-keep class com.lunaexplorer.app.work.ProcedureScheduleWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

-keep class okhttp3.internal.platform.PlatformInitializer { public <init>(); }
# LunaApplication silences the Android loggers registered under these class names.
-keepnames class okhttp3.OkHttpClient
-keepnames class okhttp3.internal.http2.Http2
-keepnames class okhttp3.internal.concurrent.TaskRunner
# Platform diagnostics bypass OkHttp's configured loggers.
-assumenosideeffects class okhttp3.internal.platform.*Platform {
    public void log(java.lang.String, int, java.lang.Throwable);
}
-keep class com.lunaexplorer.app.work.TransferJobService { public <init>(); }
-keep class com.lunaexplorer.app.terminal.TerminalService { public <init>(); }
-keep class com.lunaexplorer.app.RingtonePickerActivity { public <init>(); }
-keep class com.lunaexplorer.app.work.VaultTimeoutReceiver { public <init>(); }
-keep class com.lunaexplorer.app.ui.TerminalWorkspaceModel { public <init>(android.app.Application); }

# Room (via WorkManager)
# Room 2.6.1's consumer rule omits constructors required by reflective database initialization.
-keep class * extends androidx.room.RoomDatabase { <init>(); }

# apk-parser
# JSR-305 annotations are optional and not required at runtime.
-dontwarn javax.annotation.**
-dontwarn javax.annotation.meta.**

# commons-compress
# SevenZDictionaries reads the parsed 7z header through this private field by name.
-keep class org.apache.commons.compress.archivers.sevenz.SevenZFile { private final *** archive; }
# Ignore unavailable optional codecs and desktop Java APIs.
-dontwarn org.apache.commons.compress.**
-dontwarn org.brotli.**
-dontwarn com.github.luben.zstd.**
-dontwarn java.beans.**

# mp3agic
-keep class com.mpatric.mp3agic.** { *; }
-dontwarn com.mpatric.mp3agic.**

# zip4j
-dontwarn net.lingala.zip4j.**

# junrar
# Logs through SLF4J; optional integrations are absent on Android.
-dontwarn com.github.junrar.**

# metadata-extractor
# Directory implementations are discovered by type when a file is read.
-keep class com.drew.metadata.** { *; }
-dontwarn com.drew.**
-dontwarn com.adobe.internal.xmp.**

# smbj
# Luna uses NTLM. Kerberos, SPNEGO, and optional dependency hooks are unused on Android.
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.kerberos.**
-dontwarn javax.el.**
-dontwarn org.slf4j.**
-dontwarn org.bouncycastle.**

# dcerpc
# Android lacks this exception type; share enumeration handles the resulting linkage error.
-dontwarn java.rmi.UnmarshalException

# SMBJ event bus
# MBassador finds @Handler methods by reflection. Without them, close events never evict cached
# trees, sessions and connections, and closed handles get reused.
-keep class com.hierynomus.smbj.event.** { *; }
-keepclasseswithmembers class com.hierynomus.** { @net.engio.mbassy.listener.Handler <methods>; }
-keep class net.engio.mbassy.** { *; }

# Backblaze B2 SDK
# B2Json uses field names as the JSON member names and builds objects through annotated
# constructors found by reflection. B2Bucket and B2StartLargeFileRequest name their constructor
# parameters only through the MethodParameters attribute.
-keepattributes MethodParameters
-keep class com.backblaze.b2.client.structures.** { *; }
-keep class com.backblaze.b2.json.B2Json$* { *; }
-keepclassmembers enum com.backblaze.b2.** { *; }

# Gson reads and writes the Cryptomator key file through its annotated fields.
-keep class org.cryptomator.cryptolib.common.MasterkeyFile {
    public <init>();
    @com.google.gson.annotations.SerializedName <fields>;
}

# Shizuku
# Shizuku starts the helper in a process of its own, finding the class by name and building it by
# reflection: with a Context where its version offers one, otherwise with nothing.
-keep class com.lunaexplorer.app.storage.shizuku.FileHelperService {
    public <init>();
    public <init>(android.content.Context);
}

# Debug log
# SLF4J reflectively calls the no-argument constructor of the provider set in slf4j.provider.
-keep class com.lunaexplorer.app.debug.LunaSlf4jProvider { public <init>(); }
# The debug logger suppresses raw SMBJ messages by package name.
-keepnames class com.hierynomus.** { }

# SSHJ loads Bouncy Castle algorithm mappings and implementations by their registered names.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
# The SLF4J bridge suppresses SSHJ's raw packet and key parser logs by package name.
-keepnames class net.schmizz.** { }
# SSHJ checks for this class before reading encrypted legacy PEM keys.
-keep interface org.bouncycastle.openssl.PEMDecryptor { *; }

# JNI resolves these methods by class and method name.
-keep class com.lunaexplorer.app.terminal.NativePty { native <methods>; }
-keep class com.lunaexplorer.app.storage.cryptomator.LocalVaultFd { native <methods>; }
-keep class com.lunaexplorer.app.storage.gocryptfs.NativeVolume { native <methods>; }
-keep class com.lunaexplorer.app.storage.lunacrypt.NativeLunaCrypt { native <methods>; }
-keep class com.lunaexplorer.app.storage.lunacrypt.LunaCryptNativeEntry { <init>(java.lang.String, long, boolean, long); }
-keep class com.lunaexplorer.app.storage.lunacrypt.LunaCryptNativeException { <init>(int); }
-keep class com.lunaexplorer.app.storage.lockbox.LockboxBridge { native <methods>; }
-keep class com.lunaexplorer.app.storage.lockbox.LocalLockboxBridge { native <methods>; }
-keep class com.lunaexplorer.app.storage.lockbox.NativeLockbox {
    private byte[][] exchange(int, java.lang.String, byte[], byte[], int);
    private void emit(java.lang.String, long);
}
-keep class com.lunaexplorer.app.ui.LibassNative { native <methods>; }
-keep class com.lunaexplorer.app.storage.NativeAudio { native <methods>; }
-keep class com.lunaexplorer.app.storage.AudioConversionStreams {
    int read(byte[], int);
    void write(byte[], int);
    long seekInput(long, int);
    long seekOutput(long, int);
    void ensureActive();
}

# MuPDF initializes its Java wrappers, fields and stream callbacks by name from JNI.
-keep class com.artifex.mupdf.fitz.** { *; }
-keep class com.lunaexplorer.app.storage.PdfEditInput { public <methods>; }
-keep class com.lunaexplorer.app.storage.PdfEditOutput { public <methods>; }
-keep class com.lunaexplorer.app.storage.PdfEditQuietLog { public <methods>; }

# Tesseract and Leptonica resolve their Android bridge classes and callbacks through JNI.
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }
