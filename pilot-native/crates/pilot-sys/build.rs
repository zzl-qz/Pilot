fn main() {
    #[cfg(target_os = "macos")]
    {
        println!("cargo:rerun-if-changed=src/macos_port.c");
        cc::Build::new()
            .file("src/macos_port.c")
            .compile("pilot_macos_port");
    }
}
