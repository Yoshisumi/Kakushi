# Source from the build and package scripts. Package names are OpenWrt ABIs,
# not generic labels for all boards with a particular instruction set.
case "${KAKUSHI_TARGET:-x86_64}" in
    x86_64)
        arch=x86_64 cpu=x86_64 triple=x86_64-unknown-linux-musl
        export GOARCH=amd64 GOAMD64=v1 ;;
    armv7)
        arch=arm_cortex-a15_neon-vfpv4 cpu=arm triple=armv7-unknown-linux-musleabihf
        export GOARCH=arm GOARM=7,hardfloat ;;
    armv8)
        arch=aarch64_generic cpu=aarch64 triple=aarch64-unknown-linux-musl
        export GOARCH=arm64 GOARM64=v8.0 ;;
    *) echo "Unknown KAKUSHI_TARGET" >&2; exit 1 ;;
esac
export KAKUSHI_RUST_TARGET="$triple"
