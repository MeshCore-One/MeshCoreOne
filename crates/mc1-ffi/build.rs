fn main() {
    println!("cargo:rerun-if-changed=src/os_log_shim.c");

    let target_vendor = std::env::var("CARGO_CFG_TARGET_VENDOR").unwrap_or_default();
    if target_vendor == "apple" {
        cc::Build::new()
            .file("src/os_log_shim.c")
            .compile("mc1_os_log_shim");
    }

    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os == "android" {
        println!("cargo:rustc-link-lib=log");
    }
}
