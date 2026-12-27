#!/usr/bin/env bash
# Builds dist/SpotBridge-<version>.apk from scratch.
#
# Needs: a JDK (17+), Rust with the target armv7-linux-androideabi, the Android SDK
# (platform 34, build-tools 35.0.0) and the Android NDK r23c - the last NDK that can still
# link for Android 4.x.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

ANDROID_HOME="${ANDROID_HOME:-/opt/android/sdk}"
ANDROID_NDK="${ANDROID_NDK:-/opt/android/android-ndk-r23c}"
BUILD_TOOLS="$ANDROID_HOME/build-tools/35.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"

VERSION="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' app/AndroidManifest.xml)"
MIN_SDK=14
LIBRESPOT_REV=15e02e86c72d96dd39d548e3749f00abe39ffdde

# --- 1. librespot, pinned and patched -------------------------------------------------------
if [ ! -d native/vendor/librespot ]; then
    git clone https://github.com/librespot-org/librespot.git native/vendor/librespot
    git -C native/vendor/librespot checkout --quiet "$LIBRESPOT_REV"
    git -C native/vendor/librespot apply "$ROOT/native/patches/librespot.patch"
fi

# --- 2. Native library ----------------------------------------------------------------------
# Linked against the API 16 system libraries; the shims in native/shim cover API 14/15.
# ABIS="armeabi-v7a x86" additionally builds for the x86 emulator.
ABIS="${ABIS:-armeabi-v7a}"
# Anything but the default produces a test build, which also contains app/src-test.
TEST_SOURCES=""
if [ "$ABIS" != "armeabi-v7a" ]; then
    TEST_SOURCES="app/src-test"
fi
rm -rf build
mkdir -p build/gen build/classes build/dex build/apk dist

for abi in $ABIS; do
    case "$abi" in
        armeabi-v7a) target=armv7-linux-androideabi; clang=armv7a-linux-androideabi16-clang ;;
        x86) target=i686-linux-android; clang=i686-linux-android16-clang ;;
        *) echo "unsupported ABI: $abi" >&2; exit 1 ;;
    esac
    upper="$(echo "$target" | tr 'a-z-' 'A-Z_')"
    lower="$(echo "$target" | tr '-' '_')"
    export "CARGO_TARGET_${upper}_LINKER=$TOOLCHAIN/$clang"
    export "CC_${lower}=$TOOLCHAIN/$clang"
    export "AR_${lower}=$TOOLCHAIN/llvm-ar"
    (cd native && cargo build --release --locked --target "$target")
    so="native/target/$target/release/libspotbridge.so"

    # The link step (--no-undefined) already guarantees that every import exists on API 16.
    # Make sure the functions that are missing on Android 4.x are served by the shims.
    imports="$("$TOOLCHAIN/llvm-readelf" --dyn-syms "$so" | awk '$7 == "UND" {print $8}')"
    for symbol in epoll_create1 posix_memalign getauxval dl_iterate_phdr; do
        if echo "$imports" | grep -q "^$symbol\\(@.*\\)\\?$"; then
            echo "error: $symbol is imported, but missing on old Android versions" >&2
            exit 1
        fi
    done

    mkdir -p "build/apk/lib/$abi"
    cp "$so" "build/apk/lib/$abi/"
done

# --- 3. Resources and Java ------------------------------------------------------------------
"$BUILD_TOOLS/aapt2" compile --dir app/res -o build/res.zip
"$BUILD_TOOLS/aapt2" link -o build/base.apk -I "$ANDROID_JAR" \
    --manifest app/AndroidManifest.xml --java build/gen \
    --min-sdk-version "$MIN_SDK" --target-sdk-version 28 build/res.zip

javac -nowarn -source 8 -target 8 -encoding UTF-8 -Xlint:-options \
    -bootclasspath "$ANDROID_JAR" -classpath app/libs/jmdns-3.4.1.jar \
    -d build/classes $(find app/src build/gen $TEST_SOURCES -name '*.java')

"$BUILD_TOOLS/d8" --release --min-api "$MIN_SDK" --lib "$ANDROID_JAR" --output build/dex \
    $(find build/classes -name '*.class') app/libs/jmdns-3.4.1.jar

# --- 4. Package, align, sign ----------------------------------------------------------------
cp build/dex/classes.dex build/apk/
cp build/base.apk build/unsigned.apk
(cd build/apk && zip -q -r ../unsigned.apk classes.dex lib)
"$BUILD_TOOLS/zipalign" -f 4 build/unsigned.apk build/aligned.apk

# The signing key stays out of the repository. An APK signed with another key can only be
# installed after the old app has been uninstalled, so keep signing/ if you want updates.
KEYSTORE="${SPOTBRIDGE_KEYSTORE:-signing/spotbridge.jks}"
KEYPASS="${SPOTBRIDGE_KEYSTORE_PASSWORD:-spotbridge}"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    # SHA1withRSA: the only certificate signature every Android version back to 4.0 accepts.
    keytool -genkeypair -keystore "$KEYSTORE" -storetype JKS -storepass "$KEYPASS" \
        -keypass "$KEYPASS" -alias spotbridge -keyalg RSA -keysize 2048 -sigalg SHA1withRSA \
        -validity 20000 -dname "CN=SpotBridge" >/dev/null 2>&1
fi

if [ "$ABIS" = "armeabi-v7a" ]; then
    OUT="dist/SpotBridge-$VERSION.apk"
else
    OUT="build/SpotBridge-test.apk"
fi
"$BUILD_TOOLS/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KEYPASS" \
    --key-pass "pass:$KEYPASS" --ks-key-alias spotbridge \
    --min-sdk-version "$MIN_SDK" --v1-signing-enabled true --v2-signing-enabled true \
    --out "$OUT" build/aligned.apk
rm -f "$OUT.idsig"
"$BUILD_TOOLS/apksigner" verify --min-sdk-version "$MIN_SDK" "$OUT"
ls -l "$OUT"
