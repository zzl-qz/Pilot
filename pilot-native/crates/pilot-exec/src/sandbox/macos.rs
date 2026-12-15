use super::SandboxConfig;
use std::collections::BTreeSet;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int};
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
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

/// Canonicalizes `path` even when leaf components do not exist yet by resolving symlinks
/// on the longest existing ancestor (e.g. `/tmp/foo/new.txt` -> `/private/tmp/foo/new.txt`).
pub fn canonicalize_best_effort(path: &Path) -> PathBuf {
    if let Ok(real) = std::fs::canonicalize(path) {
        return real;
    }
    let abs = if path.is_absolute() {
        path.to_path_buf()
    } else {
        std::env::current_dir()
            .map(|cwd| cwd.join(path))
            .unwrap_or_else(|_| path.to_path_buf())
    };
    let mut missing_tail = Vec::new();
    let mut cursor = abs.as_path();
    while !cursor.exists() {
        if let Some(name) = cursor.file_name() {
            missing_tail.push(name.to_os_string());
        } else {
            break;
        }
        match cursor.parent() {
            Some(p) => cursor = p,
            None => break,
        }
    }
    let mut resolved = std::fs::canonicalize(cursor).unwrap_or_else(|_| cursor.to_path_buf());
    for seg in missing_tail.into_iter().rev() {
        resolved.push(seg);
    }
    resolved
}

fn expanded_paths(paths: &[PathBuf]) -> Vec<PathBuf> {
    let mut set = BTreeSet::new();
    for p in paths {
        let canon = canonicalize_best_effort(p);
        set.insert(canon);
        if p.is_absolute() {
            set.insert(p.clone());
        }
    }
    set.into_iter().collect()
}

pub fn build_profile(cfg: &SandboxConfig) -> String {
    let mut sb = String::with_capacity(2048);
    sb.push_str("(version 1)\n(deny default)\n");
    sb.push_str("(allow file-read*)\n(allow file-read-metadata)\n");

    for secret in expanded_paths(&cfg.deny_read) {
        sb.push_str(&format!(
            "(deny file-read* (subpath \"{}\"))\n",
            escape_sbpl(&secret)
        ));
    }

    if !cfg.read_only {
        let mut write_inputs = cfg.writable.clone();
        if let Some(ws) = &cfg.workspace {
            write_inputs.push(ws.clone());
        }
        for root in expanded_paths(&write_inputs) {
            sb.push_str(&format!(
                "(allow file-write* (subpath \"{}\"))\n",
                escape_sbpl(&root)
            ));
        }
    }
    if let Some(tmp) = &cfg.temp_dir {
        for root in expanded_paths(std::slice::from_ref(tmp)) {
            sb.push_str(&format!(
                "(allow file-write* (subpath \"{}\"))\n",
                escape_sbpl(&root)
            ));
        }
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

    for locked in expanded_paths(&cfg.deny_write) {
        sb.push_str(&format!(
            "(deny file-write* (subpath \"{}\"))\n",
            escape_sbpl(&locked)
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
    fn builds_seatbelt_profile_canonicalizing_tmp_symlinks() {
        let cfg = SandboxConfig {
            probe_only: false,
            workspace: Some(PathBuf::from("/tmp/pilot-sb-ws")),
            workdir: None,
            temp_dir: Some(PathBuf::from("/tmp/pilot-sb-priv")),
            writable: vec![PathBuf::from("/tmp/pilot-sb-ws")],
            deny_write: vec![PathBuf::from("/tmp/pilot-sb-ws/.git/hooks")],
            deny_read: vec![PathBuf::from("/tmp/pilot-sb-secret.txt")],
            deny_ports: vec![18080],
            read_only: false,
            allow_network: true,
            command: vec!["true".to_string()],
        };
        let sb = build_profile(&cfg);
        assert!(sb.contains("(deny default)"));
        assert!(sb.contains("(allow file-write* (subpath \"/private/tmp/pilot-sb-ws\"))"), "{sb}");
        assert!(sb.contains("(deny file-write* (subpath \"/private/tmp/pilot-sb-ws/.git/hooks\"))"), "{sb}");
        assert!(sb.contains("(deny file-read* (subpath \"/private/tmp/pilot-sb-secret.txt\"))"), "{sb}");
        assert!(sb.contains("(deny network-outbound (remote ip \"localhost:18080\"))"));
    }
}
