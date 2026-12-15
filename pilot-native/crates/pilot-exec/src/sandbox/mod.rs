#[cfg(target_os = "linux")]
mod linux;
#[cfg(target_os = "macos")]
mod macos;
#[cfg(target_os = "windows")]
mod windows;

use std::path::PathBuf;

#[derive(Debug, Default)]
pub struct SandboxConfig {
    pub probe_only: bool,
    pub workspace: Option<PathBuf>,
    pub workdir: Option<PathBuf>,
    pub temp_dir: Option<PathBuf>,
    pub writable: Vec<PathBuf>,
    pub deny_write: Vec<PathBuf>,
    pub deny_read: Vec<PathBuf>,
    pub deny_ports: Vec<u16>,
    pub read_only: bool,
    pub allow_network: bool,
    pub command: Vec<String>,
}

pub fn parse_args(args: &[String]) -> Result<SandboxConfig, String> {
    let mut cfg = SandboxConfig {
        allow_network: true,
        ..Default::default()
    };
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--probe" => {
                cfg.probe_only = true;
                i += 1;
            }
            "--read-only" => {
                cfg.read_only = true;
                i += 1;
            }
            "--no-network" => {
                cfg.allow_network = false;
                i += 1;
            }
            "--workspace" => {
                i += 1;
                cfg.workspace = Some(PathBuf::from(args.get(i).ok_or("--workspace requires value")?));
                i += 1;
            }
            "--workdir" => {
                i += 1;
                cfg.workdir = Some(PathBuf::from(args.get(i).ok_or("--workdir requires value")?));
                i += 1;
            }
            "--temp" => {
                i += 1;
                cfg.temp_dir = Some(PathBuf::from(args.get(i).ok_or("--temp requires value")?));
                i += 1;
            }
            "--write" => {
                i += 1;
                cfg.writable
                    .push(PathBuf::from(args.get(i).ok_or("--write requires value")?));
                i += 1;
            }
            "--deny-write" | "--deny" => {
                i += 1;
                cfg.deny_write
                    .push(PathBuf::from(args.get(i).ok_or("--deny-write requires value")?));
                i += 1;
            }
            "--deny-read" => {
                i += 1;
                cfg.deny_read
                    .push(PathBuf::from(args.get(i).ok_or("--deny-read requires value")?));
                i += 1;
            }
            "--deny-port" => {
                i += 1;
                let raw = args.get(i).ok_or("--deny-port requires value")?;
                let port = raw
                    .parse::<u16>()
                    .map_err(|_| format!("Invalid --deny-port: {raw}"))?;
                cfg.deny_ports.push(port);
                i += 1;
            }
            "--" => {
                i += 1;
                break;
            }
            other if other.starts_with('-') => {
                return Err(format!("Unknown sandbox option: {other}"));
            }
            _ => break,
        }
    }
    cfg.command = args[i..].to_vec();
    if !cfg.probe_only && cfg.command.is_empty() {
        return Err("Missing command after --".to_string());
    }
    Ok(cfg)
}

pub fn probe() -> (&'static str, bool) {
    #[cfg(target_os = "macos")]
    {
        ("macos-seatbelt-native", macos::is_available())
    }
    #[cfg(target_os = "linux")]
    {
        ("linux-landlock", linux::is_available())
    }
    #[cfg(target_os = "windows")]
    {
        ("windows-restricted-token", windows::is_available())
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux", target_os = "windows")))]
    {
        ("unsupported", false)
    }
}

pub fn run(args: &[String]) -> u8 {
    let cfg = match parse_args(args) {
        Ok(c) => c,
        Err(e) => {
            eprintln!("pilot-exec sandbox: {e}");
            return 2;
        }
    };

    if cfg.probe_only {
        let (_, ok) = probe();
        return if ok { 0 } else { 127 };
    }

    #[cfg(target_os = "macos")]
    {
        macos::exec_sandboxed(&cfg)
    }
    #[cfg(target_os = "linux")]
    {
        linux::exec_sandboxed(&cfg)
    }
    #[cfg(target_os = "windows")]
    {
        windows::exec_sandboxed(&cfg)
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux", target_os = "windows")))]
    {
        let _ = cfg;
        eprintln!("pilot-exec sandbox: unsupported OS");
        127
    }
}
