#!/bin/bash
set -e
NDK=/home/ubuntu/tools/android-sdk/ndk/27.2.12479018
CC_DIR=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
API=26
mkdir -p out/armeabi-v7a out/arm64-v8a out/x86 out/x86_64
echo "=== armeabi-v7a (32-bit ARM) ==="
$CC_DIR/armv7a-linux-androideabi${API}-clang -shared -fPIC -O3 -DXXH_INLINE_ALL -I. -Ijni-headers net_jpountz_xxhash_XXHashJNI.c -o out/armeabi-v7a/liblz4-java.so
echo "=== arm64-v8a ==="
$CC_DIR/aarch64-linux-android${API}-clang -shared -fPIC -O3 -DXXH_INLINE_ALL -I. -Ijni-headers net_jpountz_xxhash_XXHashJNI.c -o out/arm64-v8a/liblz4-java.so
echo "=== x86 ==="
$CC_DIR/i686-linux-android${API}-clang -shared -fPIC -O3 -DXXH_INLINE_ALL -I. -Ijni-headers net_jpountz_xxhash_XXHashJNI.c -o out/x86/liblz4-java.so
echo "=== x86_64 ==="
$CC_DIR/x86_64-linux-android${API}-clang -shared -fPIC -O3 -DXXH_INLINE_ALL -I. -Ijni-headers net_jpountz_xxhash_XXHashJNI.c -o out/x86_64/liblz4-java.so
echo "=== sizes ==="
ls -la out/*/liblz4-java.so
echo "=== exported xxHash symbols (arm64) ==="
$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm -D out/arm64-v8a/liblz4-java.so | grep -i "XXH64" | head -8
echo "=== 32-bit check (armeabi-v7a) ==="
file out/armeabi-v7a/liblz4-java.so
