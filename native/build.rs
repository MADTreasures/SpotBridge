fn main() {
    println!("cargo:rerun-if-changed=shim/compat.c");
    println!("cargo:rerun-if-changed=shim/harness.c");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        cc::Build::new()
            .file("shim/compat.c")
            .file("shim/harness.c")
            .flag("-fvisibility=hidden")
            .compile("sbcompat");
        // Fail the build, rather than the app at start-up, if anything the library needs
        // is missing from the oldest supported system libraries.
        println!("cargo:rustc-cdylib-link-arg=-Wl,--no-undefined");
        println!("cargo:rustc-cdylib-link-arg=-Wl,--hash-style=both");
        // The classic segment layout (headers inside the first, executable segment) is the
        // one every old Android linker and unwinder has seen.
        println!("cargo:rustc-cdylib-link-arg=-Wl,--no-rosegment");
        // Symbol lookups go through the guarded wrapper in shim/compat.c.
        println!("cargo:rustc-cdylib-link-arg=-Wl,--wrap=dlsym");
        // The same for the test harness when it is built for a device.
        println!("cargo:rustc-link-arg-examples=-Wl,--wrap=dlsym");
    }
}
