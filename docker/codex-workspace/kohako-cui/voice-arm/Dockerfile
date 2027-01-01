# IS01（ARMv7 + NEON、Debian）で動く kohako-voice を作る。使い方は build.sh。
# 元は shige0501/chibi-runtime-armv7（Apache-2.0）。chibi-runtime に NEON の計算を足したもの。版は下の 2 つで固定する。
FROM rust:1.100.1-slim-bookworm@sha256:47145dcd375f5f2a29b245a79009b5a341c6001cf42e9bff5f5e5ab9f4abf16a
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates clang-16 git libc6-dev-armel-cross llvm-16 patch qemu-user-static \
 && rustup target add armv7-unknown-linux-musleabi
WORKDIR /build
ARG ARMV7_REF=8c3329a1104d344efa69da077dd8c0e4468d5681
# ARMV7_REF の patches/armv7-neon.patch が前提にする版（その build.sh の REV）
ARG CHIBI_RUNTIME_REF=238638e7cd3e41da7103c5b9353b23d0d6eef1b4
COPY models-from-memory.patch ./
RUN set -eu; \
  get() { git init -q "$3"; git -C "$3" fetch -q --depth 1 "https://github.com/$1.git" "$2"; git -C "$3" checkout -q FETCH_HEAD; }; \
  get shige0501/chibi-runtime-armv7 "$ARMV7_REF" work/chibi-runtime-armv7; \
  cd work/chibi-runtime-armv7; \
  get simulacra-inc/chibi-runtime "$CHIBI_RUNTIME_REF" chibi-runtime; \
  git -C chibi-runtime apply ../patches/armv7-neon.patch; \
  patch -p1 < /build/models-from-memory.patch
# slowfpvmlx などの指定は元の build.sh と同じ。計算だけの C で、libc は見出し（math.h）しか使わない。
RUN mkdir -p work/neon && clang-16 --target=armv7a-linux-gnueabi -mcpu=cortex-a8 -mfpu=neon -mfloat-abi=softfp -marm -O3 -ffast-math \
    -Xclang -target-feature -Xclang -slowfpvmlx -fno-pic -ffreestanding -fno-stack-protector -Wall -isystem /usr/arm-linux-gnueabi/include \
    -c work/chibi-runtime-armv7/neon/kernels.c -o work/neon/kernels.o \
 && llvm-ar-16 rcsD work/neon/libchibi_neon.a work/neon/kernels.o
COPY Cargo.toml Cargo.lock ./
COPY src src
RUN RUSTFLAGS="-Ctarget-cpu=cortex-a8 -Ctarget-feature=-soft-float,+vfp3,+neon -Clinker=rust-lld -Clinker-flavor=ld.lld -L/build/work/neon" \
    cargo build --release --locked --target armv7-unknown-linux-musleabi \
 && cp target/armv7-unknown-linux-musleabi/release/kohako-voice /kohako-voice
# ARM の命令で動き出し、壊れた入力を断ることだけ確かめる。音の確認には声の重みが要るので、ここではできない。
RUN printf '\377\377\377\377' | qemu-arm-static -cpu cortex-a8 /kohako-voice 2>&1 | grep -qx 'kohako-voice: models'
