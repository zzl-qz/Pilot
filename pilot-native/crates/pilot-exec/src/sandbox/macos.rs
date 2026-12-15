use super::SandboxConfig;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int};
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::Command;

const DENIED_MACH_SERVICES: &[&str] = &[
    "com.apple.coreservices.appleevents",
    "com.apple.appleevents",
    "com.apple.pasteboard.1",
    "com.apple.SecurityServer.authorization",
];

const ALLOWED_DEVICES: &[&str] = &[
    "/dev/null",
    "/dev/zero",
    "/dev/urandom",
    "/dev/random",
    "/dev/tty",
    "/dev/ptmx",
    "/dev/dtracehelper",
];

extern "C" {
    fn sandbox_init(profile: *const c_char, flags: u64, errorbuf: *mut *mut c_char) -> c_int;
    fn sandbox_free_error(errorbuf: *mut c_char);
}

pub fn is_available() -> bool {
    true
}

fn escape_sbpl(path: &Path) -> String {
    let raw = path.to_string_lossy();
    raw.replace('\\', "\\\\").replace('"', "\\\"")
}

pub fn build_profile(cfg: &SandboxConfig) -> String {
    let mut sb = String::with_capacity(2048);
    sb.push_str("(version 1)\n(deny default)\n");
    sb.push_str("(allow file-read*)\n(allow file-read-metadata)\n");

    for secret in &cfg.deny_read {
        sb.push_str(&format!(
            "(deny file-read* (subpath \"{}\"))\n",
            escape_sbpl(secret)
        ));
    }

    if !cfg.read_only {
        if let Some(ws) = &cfg.workspace {
            sb.push_str(&format!(
                "(allow file-write* (subpath \"{}\"))\n",
                escape_sbpl(ws)
            ));
        }
        for root in &cfg.writable {
            sb.push_str(&format!(
                "(allow file-write* (subpath \"{}\"))\n",
                escape_sbpl(root)
            ));
        }
    }
    if let Some(tmp) = &cfg.temp_dir {
        sb.push_str(&format!(
            "(allow file-write* (subpath \"{}\"))\n",
            escape_sbpl(tmp)
        ));
    }

    sb.push_str("(allow process*)\n(allow signal)\n(allow sysctl-read)\n(allow mach*)\n");
    for svc in DENIED_MACH_SERVICES {
        sb.push_str(&format!("(deny mach-lookup (global-name \"{svc}\"))\n"));
    }
    sb.push_str("(allow ipc-posix*)\n(allow file-ioctl)\n(allow file-map-executable)\n(allow system-socket)\n");

    for dev in ALLOWED_DEVICES {
        sb.push_str(&format!("(allow file-read* (literal \"{dev}\"))\n"));
        sb.push_str(&format!("(allow file-write* (literal \"{dev}\"))\n"));
    }
    sb.push_str("(allow pseudo-tty)\n");
    sb.push_str("(allow file-read* (regex #\"^/dev/ttys[0-9]+$\"))\n");
    sb.push_str("(allow file-write* (regex #\"^/dev/ttys[0-9]+$\"))\n");

    for locked in &cfg.deny_write {
        sb.push_str(&format!(
            "(deny file-write* (subpath \"{}\"))\n",
            escape_sbpl(locked)
        ));
    }

    if cfg.allow_network {
        sb.push_str("(allow network*)\n");
        for port in &cfg.deny_ports {
            sb.push_str(&format!(
                "(deny network-outbound (remote ip \"localhost:{port}\"))\n"
            ));
        }
    } else {
        sb.push_str("(deny network*)\n");
    }

    sb
}

pub fn exec_sandboxed(cfg: &SandboxConfig) -> u8 {
    let profile = build_profile(cfg);
    let c_profile = match CString::new(profile) {
        Ok(c) => c,
        Err(e) => {
            eprintln!("pilot-exec sandbox: invalid SBPL profile: {e}");
            return 127;
        }
    };

    let mut err_buf: *mut c_char = std::ptr::null_mut();
    let rc = unsafe { sandbox_init(c_profile.as_ptr(), 0, &mut err_buf) };
    if rc != 0 {
        let msg = if !err_buf.is_null() {
            let s = unsafe { CStr::from_ptr(err_buf).to_string_lossy().into_owned() };
            unsafe { sandbox_free_error(err_buf) };
            s
        } else {
            format!("sandbox_init returned {rc}")
        };
        eprintln!("pilot-exec sandbox: failed to activate Seatbelt: {msg}");
        return 127;
    }

    let mut cmd = Command::new(&cfg.command[0]);
    cmd.args(&cfg.command[1..]);
    if let Some(dir) = &cfg.workdir {
        cmd.current_dir(dir);
    }

    let err = cmd.exec();
    eprintln!(
        "pilot-exec sandbox: exec {} failed: {err}",
        cfg.command[0]
    );
    127
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    #[test]
    fn builds_seatbelt_profile_with_locked_paths_and_blocked_ports() {
        let cfg = SandboxConfig {
            probe_only: false,
            workspace: Some(PathBuf::from("/tmp/ws")),
            workdir: None,
            temp_dir: Some(PathBuf::from("/tmp/priv")),
            writable: vec![PathBuf::from("/tmp/ws")],
            deny_write: vec![PathBuf::from("/tmp/ws/.git/hooks")],
            deny_read: vec![PathBuf::from("/Users/test/.ssh")],
            deny_ports: vec![18080],
            read_only: false,
            allow_network: true,
            command: vec!["true".to_string()],
        };
        let sb = build_profile(&cfg);
        assert!(sb.contains("(deny default)"));
        assert!(sb.contains("(allow file-write* (subpath \"/tmp/ws\"))"));
        assert!(sb.contains("(deny file-write* (subpath \"/tmp/ws/.git/hooks\"))"));
        assert!(sb.contains("(deny file-read* (subpath \"/Users/test/.ssh\"))"));
        assert!(sb.contains("(deny network-outbound (remote ip \"localhost:18080\"))"));
    }
}
