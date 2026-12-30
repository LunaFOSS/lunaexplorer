# Third-party notices

Luna Explorer uses the libraries below. Their licenses apply independently of
Luna's own license. Full license texts and notices are included in
[third-party-notices.txt](app/src/main/assets/third-party-notices.txt), which is
packaged in the APK as `assets/third-party-notices.txt`.

This inventory was checked against `app:releaseRuntimeClasspath` on
2026-10-15. The packaged text lists the exact resolved coordinates, including
transitive dependencies and platform metadata. The table groups related modules
for readability; release shrinking may remove unused code.

| Component | Resolved version(s) | License | Upstream |
| --- | --- | --- | --- |
| AndroidX and Jetpack Compose, including Emoji2 and Material icons | Compose 1.12.0, Material 3 1.4.0, Emoji2 1.4.0, icons 1.7.8; other AndroidX module versions listed in the packaged inventory | Apache-2.0 | [AndroidX](https://android.googlesource.com/platform/frameworks/support/) |
| AndroidX Media3 / ExoPlayer, including Session, Transformer and video effects | 1.11.0 | Apache-2.0 | [Media3](https://github.com/androidx/media) |
| FFmpeg and LAME audio conversion libraries | 8.1.4 and 3.100 | LGPL-2.1-or-later and LGPL-2.0-or-later | [FFmpeg source archive](https://ffmpeg.org/releases/ffmpeg-8.1.4.tar.xz), [LAME project](https://lame.sourceforge.io/), [LAME source archive](https://deb.debian.org/debian/pool/main/l/lame/lame_3.100.orig.tar.gz) |
| libass, FreeType, HarfBuzz, FriBidi | 0.17.5, 2.14.3, 14.4.0, 1.0.16 | ISC, FreeType License, Old MIT, LGPL-2.1-or-later | [libass](https://github.com/libass/libass/tree/0.17.5), [FreeType](https://freetype.org/), [HarfBuzz](https://github.com/harfbuzz/harfbuzz/tree/14.4.0), [FriBidi](https://github.com/fribidi/fribidi/tree/v1.0.16) |
| MuPDF Fitz document renderer, Java bindings, fonts and hyphenation data | 1.28.5 | AGPL-3.0-or-later, with component and data licenses in the packaged notices | [MuPDF source release](https://mupdf.com/downloads/archive/mupdf-1.28.5-source.tar.gz), [Artifex Android artifact](https://maven.ghostscript.com/com/artifex/mupdf/fitz/1.28.5/fitz-1.28.5.aar) |
| Tesseract4Android, Tesseract OCR, and tessdata_fast English model | 4.9.0, 5.5.1, 4.1.0 | Apache-2.0 | [Tesseract4Android](https://github.com/adaptech-cz/Tesseract4Android/tree/4.9.0), [Tesseract OCR](https://github.com/tesseract-ocr/tesseract/tree/5.5.1), [English model](https://github.com/tesseract-ocr/tessdata_fast/blob/4.1.0/eng.traineddata) |
| Leptonica, IJG libjpeg, and libpng (bundled with Tesseract4Android) | 1.85.0, v9f, 1.6.48 | BSD-2-Clause, IJG, libpng-2.0 | [Leptonica](https://github.com/DanBloomberg/leptonica/tree/1.85.0), [IJG libjpeg](https://www.ijg.org/files/jpegsrc.v9f.tar.gz), [libpng](https://github.com/pnggroup/libpng/tree/v1.6.48) |
| Kotlin standard library and JDK compatibility modules | 2.2.10; JDK 7/8 modules 1.8.22 | Apache-2.0 | [Kotlin](https://github.com/JetBrains/kotlin) |
| Kotlin coroutines | 1.10.2 | Apache-2.0 | [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) |
| Kotlin serialization | 1.9.0 | Apache-2.0 | [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) |
| SMBJ and ASN.1 support | SMBJ 0.14.0; asn-one 0.6.0 | Apache-2.0 | [SMBJ](https://github.com/hierynomus/smbj), [asn-one](https://github.com/hierynomus/asn-one) |
| SSHJ | 0.40.0 | Apache-2.0; bundled BSD-3-Clause and MIT notices | [SSHJ](https://github.com/hierynomus/sshj/tree/v0.40.0) |
| OkHttp and Okio (WebDAV and S3 vault transport) | 4.12.0 and 3.6.0 | Apache-2.0, bundled Public Suffix List under MPL-2.0 | [OkHttp](https://github.com/square/okhttp), [Okio](https://github.com/square/okio) |
| Termux terminal emulator and terminal view | v0.118.3 | GPL-3.0-only with Apache-2.0 and wcwidth notices | [Termux](https://github.com/termux/termux-app/tree/v0.118.3) |
| SMBJ-RPC / DCE-RPC | 0.12.1 | BSD-3-Clause | [SMBJ-RPC](https://github.com/rapid7/smbj-rpc/tree/dcerpc-0.12.1) |
| Bouncy Castle provider, PKIX and utilities | bcprov and bcutil 1.80.2; bcpkix 1.80 | Bouncy Castle License (MIT) | [Bouncy Castle](https://www.bouncycastle.org/) |
| MBassador | 1.3.0 | MIT | [MBassador](https://github.com/bennidi/mbassador/tree/1.3.0) |
| SLF4J API | 2.0.17 | MIT | [SLF4J](https://www.slf4j.org/) |
| Backblaze B2 SDK for Java (core) | 6.5.0 | MIT | [b2-sdk-java](https://github.com/Backblaze/b2-sdk-java/tree/v6.5.0) |
| Shizuku API (api, provider, aidl, shared) | 13.1.5 | MIT | [Shizuku-API](https://github.com/RikkaApps/Shizuku-API) |
| Zip4j | 2.11.5 | Apache-2.0 | [Zip4j](https://github.com/srikanth-lingala/zip4j) |
| XZ for Java | 1.10 | 0BSD | [XZ for Java](https://github.com/tukaani-project/xz-java/tree/v1.10) |
| Apache Commons Compress, Codec, IO, Lang and Net | 1.28.0; 1.19.0; 2.21.0; 3.18.0; 3.13.0 | Apache-2.0 | [Apache Commons](https://commons.apache.org/) |
| junrar | 8.1.1 | UnRAR License | [junrar](https://github.com/junrar/junrar/tree/v8.1.1) |
| Metadata Extractor | 2.21.0 | Apache-2.0 | [Metadata Extractor](https://github.com/drewnoakes/metadata-extractor/tree/2.21.0) |
| Adobe XMP Core | 6.1.11 | BSD-3-Clause, as declared in release metadata | [Published artifact and POM](https://repo.maven.apache.org/maven2/com/adobe/xmp/xmpcore/6.1.11/) |
| APK Parser | 2.6.10 | BSD-2-Clause | [APK Parser](https://github.com/hsiafan/apk-parser/tree/v2.6.10) |
| mp3agic | 0.9.1 | MIT | [mp3agic](https://github.com/mpatric/mp3agic/tree/mp3agic-0.9.1) |
| Highlights | 1.1.0 | Apache-2.0 | [Highlights](https://github.com/SnipMeDev/Highlights) |
| Guava and failureaccess | 33.3.1-android; 1.0.2 | Apache-2.0 | [Guava](https://github.com/google/guava) |
| Java annotations: JSR-305, Error Prone, J2ObjC, JetBrains and JSpecify | 3.0.2; 2.28.0; 3.0.0; 23.0.0; 1.0.0 | Apache-2.0 | [JSR-305](https://code.google.com/archive/p/jsr-305/), [Error Prone](https://github.com/google/error-prone), [J2ObjC](https://github.com/google/j2objc), [JetBrains](https://github.com/JetBrains/java-annotations), [JSpecify](https://github.com/jspecify/jspecify) |
| Checker Framework qualifiers | 3.43.0 | MIT | [Checker Framework](https://github.com/typetools/checker-framework) |
| gocryptfs native backend and desktop test fixtures | libgocryptfs 6c9b64d5; fixtures from gocryptfs v2.6.1 | MIT | [libgocryptfs](https://github.com/hardcore-sushi/libgocryptfs/tree/6c9b64d5e36919ffcad05c9287a19e4911257e4c), [gocryptfs](https://github.com/rfjakob/gocryptfs/tree/v2.6.1/tests/example_filesystems) |
| LunaCrypt library | 0.6.0 (`1fa24984`) without CLI | GPL-3.0-only | [LunaCrypt](https://github.com/LunaFOSS/lunacrypt/tree/1fa2498498b312a60faa4865b3aeccf0e93ea1c4) |
| LunaLockbox library | 1.0.0 (`7ddc5b10`) with local storage and adapted CLI manifest parser, without separate transport crates | GPL-3.0-only | [LunaLockbox](https://github.com/LunaFOSS/lunalockbox/tree/7ddc5b1051da0f2e0cf73890d09b345cb515c3a6) |
| LunaLockbox tag manifest reader | Serde 1.0.230 and serde_json 1.0.157 | MIT OR Apache-2.0 | [Serde](https://github.com/serde-rs/serde), [serde_json](https://github.com/serde-rs/json) |
| LunaCrypt and LunaLockbox Android file locking and build support | nix 0.31.4 and 0.32.0 (64-bit Android), cfg_aliases 0.2.2 (build-time) | MIT | [nix 0.31.4](https://crates.io/crates/nix/0.31.4), [nix 0.32.0](https://crates.io/crates/nix/0.32.0), [cfg_aliases](https://crates.io/crates/cfg_aliases/0.2.2) |
| Rust runtime and Android dependencies for LunaCrypt and LunaLockbox, including RustCrypto, Bytecode Alliance and Unicode crates | Rust toolchain and versions in the [native Cargo.lock](app/src/main/cpp/lunacrypt/Cargo.lock) | MIT, Apache-2.0, Apache-2.0 with LLVM exception, Unicode-3.0, Unlicense and Zlib | [Rust](https://www.rust-lang.org/), [RustCrypto](https://github.com/RustCrypto), [Bytecode Alliance](https://github.com/bytecodealliance) |
| Cryptomator cryptolib and siv-mode | 2.2.0 and 1.5.2 | AGPL-3.0 and MIT, with bundled Bouncy Castle code | [cryptolib](https://github.com/cryptomator/cryptolib/tree/2.2.0), [siv-mode](https://github.com/cryptomator/siv-mode/tree/1.5.2) |
| Gson | 2.10.1 | Apache-2.0 | [Gson](https://github.com/google/gson/tree/gson-parent-2.10.1) |
| Go runtime, golang.org/x/crypto and golang.org/x/sys | toolchain, v0.59.0, v0.50.0 | BSD-3-Clause | [Go](https://go.dev/), [Go cryptography](https://pkg.go.dev/golang.org/x/crypto), [Go syscalls](https://pkg.go.dev/golang.org/x/sys) |
| EME and jacobsa-crypto | v1.1.2 and v1.1.0 | MIT and Apache-2.0 | [EME](https://github.com/rfjakob/eme), [jacobsa-crypto](https://github.com/aperturerobotics/jacobsa-crypto) |

The native vault backend uses libgocryptfs's Go filesystem and cryptography
packages. Luna supplies the volume lifetime, JNI bindings, exclusive
publication, and storage-provider adapter. The Go toolchain builds the native
libraries from source for each Android ABI.

LunaCrypt and LunaLockbox are built from pinned source revisions with Cargo
for each Android ABI. Both CLIs are disabled. Luna uses the built-in LunaLockbox local
backend and supplies WebDAV and SMB adapters. On 32-bit Android shared storage
Luna uses a compatibility adapter with libc for file locks and getrandom for
temporary names.
The packaged notices record Android runtime crate
versions and preserve the license and copyright texts for runtime and build support.
For saved-password unlock, Luna's native bridge also uses the listed rustix
and nix crates for file locking and SHA-2 for the encrypted header fingerprint.

Commons Net supplies FTP and FTPS. SSHJ supplies SFTP and SSH authentication,
with Bouncy Castle's PKIX and utility modules for private-key parsing.
Media3 Transformer and effects supply clip export and subtitle burn-in.
FFmpeg and LAME supply offline audio conversion. The Android NDK builds their shared libraries from the source archives linked above. [MediaSources.cmake](app/src/main/cpp/MediaSources.cmake) disables LAME’s default diagnostic callbacks and builds FFmpeg without GPL and nonfree components, network protocols, or hardware codecs.
Libass renders authored ASS and SSA subtitles using FreeType, HarfBuzz, and
FriBidi. The Android NDK builds them from pinned source releases. FriBidi is
linked as a separate shared library.
Tesseract4Android supplies on-device PDF text recognition. The packaged notices
identify the English recognition model by source and SHA-256 and include the
licenses for the native libraries in the Android artifact.
The Termux libraries interpret terminal output and draw it on Android Canvas.
Luna supplies the local PTY and SSH connections.

The packaged notices preserve the five Apache Commons `NOTICE.txt` files,
SSHJ's upstream `NOTICE`, component-specific MIT/BSD notices, and the Media3 Sonic attribution. Common
Apache 2.0 terms appear once. Each copied text identifies its source artifact
or release URL.

junrar is distributed under the UnRAR license: free use in software that
handles RAR archives, but the code may not be used to re-create the RAR
compression algorithm. Luna reads RAR archives only. junrar's own SLF4J
dependency is excluded in favour of the SLF4J API version listed above.

Adobe XMP Core's entry identifies its verified vendor and metadata-declared
license, followed by standard BSD-3-Clause terms. It does not claim to reproduce
a copyright notice from its 6.1.11 JAR. SMBJ-RPC's release notice is preserved
as supplied, with standard BSD-3-Clause terms provided separately.

The repository also contains the Apache-2.0 Gradle wrapper. Keep its script
headers and the license embedded in `gradle/wrapper/gradle-wrapper.jar`. Build
and test dependencies are downloaded by Gradle and are outside this release
runtime inventory.

When changing dependencies, regenerate the resolved list with
`./gradlew :app:dependencies --configuration releaseRuntimeClasspath`, check
the new artifacts' license and notice texts, and update both notice files.
Check the resulting APK contains `assets/third-party-notices.txt`; relying only
on library `META-INF` resources can lose notices during Android packaging.
