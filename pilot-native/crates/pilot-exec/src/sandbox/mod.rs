#[cfg(target_os = "macos")]
mod macos;

use std::path::PathBuf;

/// 沙箱职责边界（每平台保持唯一主实现，避免双份维护）：
/// - macOS：本模块直接调用 `sandbox_init()` 启用内核 Seatbelt，替代已废弃的 `/usr/bin/sandbox-exec`；
/// - Linux：由 Java 侧 `OsSandbox` 统一委派 `bwrap`（完整支持 mount/net namespace 与子路径拒绝）；
/// - Windows：由 Java 侧 `OsSandbox` 统一委派 `pilot-sandbox.exe`（已验证的受限令牌 + DACL 实现）。
#[derive(Debug, Default)]
#[cfg_attr(not(target_os = "macos"), allow(dead_code))]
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
        ("delegated-to-bwrap", false)
    }
    #[cfg(target_os = "windows")]
    {
        ("delegated-to-pilot-sandbox", false)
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
        let _ = cfg;
        eprintln!("pilot-exec sandbox: Linux sandboxing is handled by bubblewrap (bwrap)");
        127
    }
    #[cfg(target_os = "windows")]
    {
        let _ = cfg;
        eprintln!("pilot-exec sandbox: Windows sandboxing is handled by pilot-sandbox.exe");
        127
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux", target_os = "windows")))]
    {
        let _ = cfg;
        eprintln!("pilot-exec sandbox: unsupported OS");
        127
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_sandbox_flags_and_rejects_missing_command() {
        let args: Vec<String> = vec![
            "--workspace",
            "/tmp/ws",
            "--read-only",
            "--no-network",
            "--deny-read",
            "/tmp/secret",
            "--deny-port",
            "8080",
            "--",
            "echo",
            "ok",
        ]
        .into_iter()
        .map(String::from)
        .collect();
        let cfg = parse_args(&args).unwrap();
        assert!(cfg.read_only);
        assert!(!cfg.allow_network);
        assert_eq!(cfg.deny_ports, vec![8080]);
        assert_eq!(cfg.command, vec!["echo", "ok"]);

        assert!(parse_args(&["--read-only".to_string()]).is_err());
        assert!(parse_args(&["--deny-port".to_string(), "notaport".to_string()]).is_err());
        assert!(parse_args(&["--probe".to_string()]).unwrap().probe_only);
    }
}
