mod pty;
mod sandbox;

use serde::Serialize;
use std::io::Read;
use std::process::ExitCode;

#[derive(Serialize)]
struct ProbeReport {
    version: &'static str,
    os: &'static str,
    arch: &'static str,
    pty_supported: bool,
    sandbox_backend: &'static str,
    sandbox_available: bool,
}

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.is_empty() {
        eprintln!("Usage: pilot-exec <probe|pty|sandbox|awake|port-inspect> [args...]");
        return ExitCode::from(2);
    }

    match args[0].as_str() {
        "probe" => {
            let (backend, available) = sandbox::probe();
            let report = ProbeReport {
                version: env!("CARGO_PKG_VERSION"),
                os: std::env::consts::OS,
                arch: std::env::consts::ARCH,
                pty_supported: true,
                sandbox_backend: backend,
                sandbox_available: available,
            };
            println!(
                "{}",
                serde_json::to_string(&report).unwrap_or_else(|_| "{}".to_string())
            );
            ExitCode::SUCCESS
        }
        "pty" => ExitCode::from(pty::run(&args[1..])),
        "sandbox" => ExitCode::from(sandbox::run(&args[1..])),
        "awake" => run_awake(),
        "port-inspect" => run_port_inspect(&args[1..]),
        other => {
            eprintln!("Unknown subcommand: {other}");
            ExitCode::from(2)
        }
    }
}

fn run_awake() -> ExitCode {
    match pilot_sys::acquire_awake() {
        Ok(_) => {
            // Hold assertion until stdin closes (EOF) or process terminates.
            let mut buf = [0u8; 64];
            let mut stdin = std::io::stdin().lock();
            loop {
                match stdin.read(&mut buf) {
                    Ok(0) | Err(_) => break,
                    Ok(_) => continue,
                }
            }
            let _ = pilot_sys::release_awake();
            ExitCode::SUCCESS
        }
        Err(e) => {
            eprintln!("pilot-exec awake failed: {e}");
            ExitCode::from(1)
        }
    }
}

fn run_port_inspect(args: &[String]) -> ExitCode {
    let Some(port) = args.first().and_then(|s| s.parse::<u16>().ok()) else {
        eprintln!("Usage: pilot-exec port-inspect <port>");
        return ExitCode::from(2);
    };
    let info = pilot_sys::inspect_port(port);
    println!(
        "{}",
        serde_json::to_string(&info).unwrap_or_else(|_| "{}".to_string())
    );
    ExitCode::SUCCESS
}
