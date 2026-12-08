# Native xxHash for Bridge

The xxHash64 used by Bridge is native C, compiled from the
official xxHash source (v0.8.3, `xxhash.h`) plus the JNI
wrapper from lz4-java (`net_jpountz_xxhash_XXHashJNI.c`).
The library never shipped a 32-bit ARM build, so this
directory exists to build all four Android ABIs ourselves.

## What is here

- `xxhash.h` — official xxHash, v0.8.3. With `XXH_INLINE_ALL`
  it is the whole implementation, no separate .c needed.
- `net_jpountz_xxhash_XXHashJNI.c` — lz4-java's JNI wrapper.
  It exposes the exact methods lz4-java's `XXHashJNI` Java
  class declares, so the Java side needs no change. Only the
  xxHash methods are compiled; the LZ4 compression part of
  lz4-java is not included and not needed.
- `net_jpountz_xxhash_XXHashJNI.h` — minimal JNI header. The
  C file defines all the functions itself; this only needs to
  exist and pull in `jni.h` (javac -h needs source, not a
  .class, so it was written by hand).
- `build.sh` — compiles `liblz4-java.so` for all four ABIs
  with the NDK clang. Output goes to `out/<abi>/`.

## How to rebuild

On the build VM (NL), with the NDK installed:

```
./build.sh
```

Then copy the four outputs into `app/src/main/jniLibs/`:

```
out/armeabi-v7a/liblz4-java.so  -> app/src/main/jniLibs/armeabi-v7a/
out/arm64-v8a/liblz4-java.so    -> app/src/main/jniLibs/arm64-v8a/
out/x86/liblz4-java.so          -> app/src/main/jniLibs/x86/
out/x86_64/liblz4-java.so       -> app/src/main/jniLibs/x86_64/
```

The .so only depends on `libc.so` and `libdl.so`, which are
on every Android device. Each one is about 12 KB. The app
picks the native instance when the .so loads and falls back
to the pure-Java instance otherwise.
