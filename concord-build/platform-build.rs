use std::{env, path::PathBuf, process::Command};

fn main() {
    if env::var("CARGO_CFG_TARGET_OS").unwrap() != "android" {
        return;
    }
    let target = env::var("TARGET").unwrap().replace('-', "_");
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    let tool = |name: &str| {
        let key = format!("{name}_{target}");
        println!("cargo:rerun-if-env-changed={key}");
        Command::new(env::var_os(&key).expect("missing NDK tool"))
    };
    println!("cargo:rerun-if-changed=platform_dns_android.c");
    let object = out.join("platform_dns.o");
    let status = tool("CC")
        .args([
            "-O2",
            "-fPIC",
            "-fvisibility=hidden",
            "-Wall",
            "-Wextra",
            "-Werror",
        ])
        .args(["-c", "platform_dns_android.c", "-o"])
        .arg(&object)
        .status()
        .unwrap();
    assert!(status.success(), "NDK DNS compilation failed");
    let status = tool("AR")
        .arg("crs")
        .arg(out.join("libkakushi_dns.a"))
        .arg(object)
        .status()
        .unwrap();
    assert!(status.success(), "NDK DNS archive failed");
    println!("cargo:rustc-link-search=native={}", out.display());
    println!("cargo:rustc-link-lib=static=kakushi_dns");
    println!("cargo:rustc-link-lib=dl");
}
