#!/bin/sh
# Builds one test APK per ABI for the USB DVD branch:
# - native code (VLC, medialibrary) in release mode, then stripped
# - "dev" packaging: package org.videolan.vlc.debug, signed with the local
#   debug key, so it installs next to the official VLC
#
# Usage, from the vlc-android root:
#   ANDROID_SDK=... NDK_32=<NDK r21> NDK_64=<NDK r27-r29> \
#       buildsystem/usb-dvd-release.sh [abi...]
# ABIs default to: armeabi-v7a arm64-v8a x86_64
# PACKAGE_ONLY=1 reuses the native code already built (when only the app
# changed) and only packages the APKs.
# Output: $OUT (default ./usb-dvd-release) with the APKs and SHA256SUMS.
set -e

: "${ANDROID_SDK:?set ANDROID_SDK to the Android SDK}"
: "${NDK_32:?set NDK_32 to NDK r21 (needed by libvlcjni-3.x for 32-bit ABIs)}"
: "${NDK_64:?set NDK_64 to NDK r27-r29 (needed for 64-bit ABIs)}"
ABIS=${*:-"armeabi-v7a arm64-v8a x86_64"}
OUT=${OUT:-$(pwd -P)/usb-dvd-release}
TAG=${TAG:-usbdvd}
KEYSTORE=${KEYSTORE:-$HOME/.android/debug.keystore}
BUILD_TOOLS=$(ls -d "$ANDROID_SDK"/build-tools/* | sort -V | tail -n 1)
STRIP=$NDK_64/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip

# VLC builds its own meson; prefer it over a broken system one
PATH="$(pwd -P)/libvlcjni/vlc/extras/tools/build/bin:$PATH"
export ANDROID_SDK PATH

[ "$PACKAGE_ONLY" = 1 ] || for abi in $ABIS; do
    case $abi in
        armeabi-v7a|x86) ndk=$NDK_32 ;;
        *)               ndk=$NDK_64 ;;
    esac
    # meson keeps the flags of an existing build directory: start over so
    # medialibrary is built with the release flags (-O3, no assertions)
    rm -rf "medialibrary/medialibrary/build-android-$abi"
    ANDROID_NDK=$ndk buildsystem/compile.sh -a "$abi" --release
done

./gradlew assembleDev
SRC=$(ls -t application/app/build/outputs/apk/dev/VLC-Android-*-all.apk | head -n 1)
VERSION=$(basename "$SRC" | sed 's/^VLC-Android-\(.*\)-all\.apk$/\1/')

mkdir -p "$OUT"
for abi in $ABIS; do
    work=$(mktemp -d)
    apk="$work/app.apk"
    cp "$SRC" "$apk"
    # keep only this ABI's native code, stripped
    unzip -q "$apk" "lib/$abi/*" -d "$work"
    "$STRIP" --strip-unneeded "$work/lib/$abi/"*.so
    zip -q -d "$apk" 'lib/*' 'META-INF/CERT.SF' 'META-INF/CERT.RSA' 'META-INF/MANIFEST.MF'
    (cd "$work" && zip -q -r app.apk "lib/$abi")
    "$BUILD_TOOLS/zipalign" -f -p 4 "$apk" "$apk.aligned"
    out="$OUT/VLC-Android-$VERSION-$TAG-$abi.apk"
    "$BUILD_TOOLS/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android \
        --ks-key-alias androiddebugkey --key-pass pass:android \
        --out "$out" "$apk.aligned"
    rm -rf "$work" "$out.idsig"
done

(cd "$OUT" && sha256sum *.apk > SHA256SUMS && cat SHA256SUMS)
