#!/bin/sh
# Builds the Rust core into public/pkg. The result is committed, so deploying needs no Rust.
set -eu
cd "$(dirname "$0")"

# Keeps the builder's home directory out of the committed binary.
export RUSTFLAGS="--remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=/cargo"
cargo build --manifest-path ../core/Cargo.toml -p artha-wasm --target wasm32-unknown-unknown --release
wasm-bindgen --target web --no-typescript --out-dir public/pkg ../core/target/wasm32-unknown-unknown/release/artha_wasm.wasm

# CI fails when the core changed and public/pkg was not rebuilt.
(cd ../core && find Cargo.toml Cargo.lock */Cargo.toml */src -type f | LC_ALL=C sort | xargs cat | shasum -a 256 | cut -d' ' -f1) > core.sha256
