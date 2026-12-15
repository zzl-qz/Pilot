use super::SandboxConfig;
use std::ffi::CString;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::Command;

const SYS_LANDLOCK_CREATE_RULESET: libc::c_long = 444;
const SYS_LANDLOCK_ADD_RULE: libc::c_long = 445;
const SYS_LANDLOCK_RESTRICT_SELF: libc::c_long = 446;

const LANDLOCK_CREATE_RULESET_VERSION: u32 = 1 << 0;
const LANDLOCK_RULE_PATH_BENEATH: u32 = 1;

const LANDLOCK_ACCESS_FS_EXECUTE: u64 = 1 << 0;
const LANDLOCK_ACCESS_FS_WRITE_FILE: u64 = 1 << 1;
const LANDLOCK_ACCESS_FS_READ_FILE: u64 = 1 << 2;
const LANDLOCK_ACCESS_FS_READ_DIR: u64 = 1 << 3;
const LANDLOCK_ACCESS_FS_REMOVE_DIR: u64 = 1 << 4;
const LANDLOCK_ACCESS_FS_REMOVE_FILE: u64 = 1 << 5;
const LANDLOCK_ACCESS_FS_MAKE_CHAR: u64 = 1 << 6;
const LANDLOCK_ACCESS_FS_MAKE_DIR: u64 = 1 << 7;
const LANDLOCK_ACCESS_FS_MAKE_REG: u64 = 1 << 8;
const LANDLOCK_ACCESS_FS_MAKE_SOCK: u64 = 1 << 9;
const LANDLOCK_ACCESS_FS_MAKE_FIFO: u64 = 1 << 10;
const LANDLOCK_ACCESS_FS_MAKE_BLOCK: u64 = 1 << 11;
const LANDLOCK_ACCESS_FS_MAKE_SYM: u64 = 1 << 12;

const FS_FILE_READ_MASK: u64 = LANDLOCK_ACCESS_FS_EXECUTE | LANDLOCK_ACCESS_FS_READ_FILE;
const FS_FILE_WRITE_MASK: u64 = LANDLOCK_ACCESS_FS_WRITE_FILE;
const FS_DIR_READ_MASK: u64 = FS_FILE_READ_MASK | LANDLOCK_ACCESS_FS_READ_DIR;
const FS_DIR_WRITE_MASK: u64 = FS_FILE_WRITE_MASK
    | LANDLOCK_ACCESS_FS_REMOVE_DIR
    | LANDLOCK_ACCESS_FS_REMOVE_FILE
    | LANDLOCK_ACCESS_FS_MAKE_CHAR
    | LANDLOCK_ACCESS_FS_MAKE_DIR
    | LANDLOCK_ACCESS_FS_MAKE_REG
    | LANDLOCK_ACCESS_FS_MAKE_SOCK
    | LANDLOCK_ACCESS_FS_MAKE_FIFO
    | LANDLOCK_ACCESS_FS_MAKE_BLOCK
    | LANDLOCK_ACCESS_FS_MAKE_SYM;

#[repr(C)]
struct LandlockRulesetAttr {
    handled_access_fs: u64,
}

#[repr(C, packed)]
struct LandlockPathBeneathAttr {
    allowed_access: u64,
    parent_fd: i32,
}

pub fn landlock_abi_version() -> i32 {
    let rc = unsafe {
        libc::syscall(
            SYS_LANDLOCK_CREATE_RULESET,
            std::ptr::null::<LandlockRulesetAttr>(),
            0usize,
            LANDLOCK_CREATE_RULESET_VERSION,
        )
    };
    rc as i32
}

/// Landlock alone cannot subtract `--deny-read` / `--deny-write` subpaths inside allowed roots
/// nor isolate network namespaces; report `false` here so `OsSandbox` never bypasses `bwrap`
/// or `strictMode()` fail-closed guarantees on Linux.
pub fn is_available() -> bool {
    false
}

fn add_path_rule(ruleset_fd: i32, path: &Path, is_dir: bool, allow_write: bool) -> Result<(), String> {
    let cpath = CString::new(path.as_os_str().as_bytes())
        .map_err(|_| format!("invalid path: {}", path.display()))?;
    let fd = unsafe { libc::open(cpath.as_ptr(), libc::O_PATH | libc::O_CLOEXEC) };
    if fd < 0 {
        return Err(format!("open O_PATH failed for {}", path.display()));
    }
    let access = if is_dir {
        if allow_write {
            FS_DIR_READ_MASK | FS_DIR_WRITE_MASK
        } else {
            FS_DIR_READ_MASK
        }
    } else if allow_write {
        FS_FILE_READ_MASK | FS_FILE_WRITE_MASK
    } else {
        FS_FILE_READ_MASK
    };
    let attr = LandlockPathBeneathAttr {
        allowed_access: access,
        parent_fd: fd,
    };
    let rc = unsafe {
        libc::syscall(
            SYS_LANDLOCK_ADD_RULE,
            ruleset_fd,
            LANDLOCK_RULE_PATH_BENEATH,
            &attr as *const LandlockPathBeneathAttr,
            0u32,
        )
    };
    unsafe {
        libc::close(fd);
    }
    if rc != 0 {
        return Err(format!(
            "landlock_add_rule failed for {} (errno={})",
            path.display(),
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
}

pub fn exec_sandboxed(cfg: &SandboxConfig) -> u8 {
    if landlock_abi_version() < 1 {
        eprintln!("pilot-exec sandbox: Linux Landlock ABI unavailable on this kernel");
        return 127;
    }
    // Fail closed whenever caller requests subpath denials or network isolation that Landlock cannot enforce.
    if !cfg.deny_read.is_empty() || !cfg.deny_write.is_empty() || !cfg.allow_network {
        eprintln!(
            "pilot-exec sandbox: Linux Landlock cannot enforce --deny-read / --deny-write / --no-network; use bubblewrap (bwrap)"
        );
        return 127;
    }

    let attr = LandlockRulesetAttr {
        handled_access_fs: FS_DIR_READ_MASK | FS_DIR_WRITE_MASK,
    };
    let ruleset_fd = unsafe {
        libc::syscall(
            SYS_LANDLOCK_CREATE_RULESET,
            &attr as *const LandlockRulesetAttr,
            std::mem::size_of::<LandlockRulesetAttr>(),
            0u32,
        )
    } as i32;
    if ruleset_fd < 0 {
        eprintln!("pilot-exec sandbox: landlock_create_ruleset failed");
        return 127;
    }

    let mut rules_ok = add_path_rule(ruleset_fd, Path::new("/"), true, false);
    if rules_ok.is_ok() {
        for dev in ["/dev/null", "/dev/zero", "/dev/tty", "/dev/ptmx"] {
            let p = Path::new(dev);
            if p.exists() {
                if let Err(e) = add_path_rule(ruleset_fd, p, false, true) {
                    rules_ok = Err(e);
                    break;
                }
            }
        }
    }
    if rules_ok.is_ok() && Path::new("/dev/pts").is_dir() {
        rules_ok = add_path_rule(ruleset_fd, Path::new("/dev/pts"), true, true);
    }
    if rules_ok.is_ok() {
        if let Some(tmp) = &cfg.temp_dir {
            if tmp.is_dir() {
                rules_ok = add_path_rule(ruleset_fd, tmp, true, true);
            }
        }
    }
    if rules_ok.is_ok() && !cfg.read_only {
        if let Some(ws) = &cfg.workspace {
            if ws.is_dir() {
                rules_ok = add_path_rule(ruleset_fd, ws, true, true);
            }
        }
        if rules_ok.is_ok() {
            for root in &cfg.writable {
                if root.is_dir() {
                    if let Err(e) = add_path_rule(ruleset_fd, root, true, true) {
                        rules_ok = Err(e);
                        break;
                    }
                }
            }
        }
    }

    if let Err(err) = rules_ok {
        unsafe {
            libc::close(ruleset_fd);
        }
        eprintln!("pilot-exec sandbox: {err}");
        return 127;
    }

    unsafe {
        if libc::prctl(libc::PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0 {
            libc::close(ruleset_fd);
            eprintln!("pilot-exec sandbox: PR_SET_NO_NEW_PRIVS failed");
            return 127;
        }
        let _ = libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGTERM, 0, 0, 0);
        if libc::syscall(SYS_LANDLOCK_RESTRICT_SELF, ruleset_fd, 0u32) != 0 {
            libc::close(ruleset_fd);
            eprintln!("pilot-exec sandbox: landlock_restrict_self failed");
            return 127;
        }
        libc::close(ruleset_fd);
    }

    let mut cmd = Command::new(&cfg.command[0]);
    cmd.args(&cfg.command[1..]);
    if let Some(dir) = &cfg.workdir {
        cmd.current_dir(dir);
    }
    let err = cmd.exec();
    eprintln!("pilot-exec sandbox: exec {} failed: {err}", cfg.command[0]);
    127
}
