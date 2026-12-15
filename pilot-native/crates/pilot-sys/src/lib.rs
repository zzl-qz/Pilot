use serde::{Deserialize, Serialize};
use std::sync::Mutex;

#[derive(Debug, Clone, Deserialize)]
pub struct PortInspectRequest {
    pub port: u16,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PortOccupantInfo {
    pub found: bool,
    pub port: u16,
    pub pid: u64,
    pub process_name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AwakeStatus {
    pub active: bool,
    pub backend: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct SignalProcessRequest {
    pub pid: u64,
    pub signal: String,
    #[serde(default)]
    pub group_if_leader: bool,
    #[serde(default)]
    pub only_if_group_leader: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SignalProcessResult {
    pub supported: bool,
    pub delivered: bool,
    pub signaled_group: bool,
}

#[cfg(unix)]
mod unix_signal {
    const SIGINT: i32 = 2;
    const SIGKILL: i32 = 9;
    const SIGTERM: i32 = 15;

    extern "C" {
        fn getpgid(pid: i32) -> i32;
        fn kill(pid: i32, sig: i32) -> i32;
    }

    pub fn send(
        pid: u64,
        signal: &str,
        group_if_leader: bool,
        only_if_group_leader: bool,
    ) -> super::SignalProcessResult {
        let sig_num = match signal.trim().trim_start_matches('-').to_ascii_uppercase().as_str() {
            "INT" | "SIGINT" => SIGINT,
            "KILL" | "SIGKILL" => SIGKILL,
            "TERM" | "SIGTERM" => SIGTERM,
            _ => {
                return super::SignalProcessResult {
                    supported: true,
                    delivered: false,
                    signaled_group: false,
                };
            }
        };
        if pid <= 1 || pid > i32::MAX as u64 {
            return super::SignalProcessResult {
                supported: true,
                delivered: false,
                signaled_group: false,
            };
        }
        let target = pid as i32;
        let self_pid = std::process::id() as i32;
        if target == self_pid {
            return super::SignalProcessResult {
                supported: true,
                delivered: false,
                signaled_group: false,
            };
        }
        if group_if_leader || only_if_group_leader {
            let target_pgid = unsafe { getpgid(target) };
            let self_pgid = unsafe { getpgid(self_pid) };
            let independent_leader =
                target_pgid == target && self_pgid > 0 && target_pgid != self_pgid;
            if independent_leader {
                let rc = unsafe { kill(-target, sig_num) };
                return super::SignalProcessResult {
                    supported: true,
                    delivered: rc == 0,
                    signaled_group: true,
                };
            }
            if only_if_group_leader {
                return super::SignalProcessResult {
                    supported: true,
                    delivered: false,
                    signaled_group: false,
                };
            }
        }
        let rc = unsafe { kill(target, sig_num) };
        super::SignalProcessResult {
            supported: true,
            delivered: rc == 0,
            signaled_group: false,
        }
    }
}

/// Sends a POSIX signal (INT / TERM / KILL) directly via syscalls without spawning `ps` or `kill`.
pub fn signal_process(req: &SignalProcessRequest) -> SignalProcessResult {
    #[cfg(unix)]
    {
        unix_signal::send(
            req.pid,
            &req.signal,
            req.group_if_leader,
            req.only_if_group_leader,
        )
    }
    #[cfg(not(unix))]
    {
        let _ = req;
        SignalProcessResult {
            supported: false,
            delivered: false,
            signaled_group: false,
        }
    }
}

static AWAKE_GUARD: Mutex<Option<AwakeHold>> = Mutex::new(None);

struct AwakeHold {
    ref_count: usize,
    #[cfg(target_os = "macos")]
    assertion_id: u32,
    #[cfg(target_os = "windows")]
    stop_tx: Option<std::sync::mpsc::Sender<()>>,
    #[cfg(target_os = "windows")]
    holder_thread: Option<std::thread::JoinHandle<()>>,
    #[cfg(target_os = "linux")]
    child: Option<std::process::Child>,
    backend: &'static str,
}

#[cfg(target_os = "macos")]
mod macos_awake {
    use std::ffi::c_void;

    type CFStringRef = *const c_void;
    type IOReturn = i32;
    type IOPMAssertionID = u32;
    type IOPMAssertionLevel = u32;

    const K_IOPM_ASSERTION_LEVEL_ON: IOPMAssertionLevel = 255;
    const K_CF_STRING_ENCODING_UTF8: u32 = 0x0800_0100;

    #[link(name = "IOKit", kind = "framework")]
    extern "C" {
        fn IOPMAssertionCreateWithName(
            assertion_type: CFStringRef,
            assertion_level: IOPMAssertionLevel,
            assertion_name: CFStringRef,
            assertion_id: *mut IOPMAssertionID,
        ) -> IOReturn;
        fn IOPMAssertionRelease(assertion_id: IOPMAssertionID) -> IOReturn;
    }

    #[link(name = "CoreFoundation", kind = "framework")]
    extern "C" {
        fn CFStringCreateWithCString(
            alloc: *const c_void,
            c_str: *const std::ffi::c_char,
            encoding: u32,
        ) -> CFStringRef;
        fn CFRelease(cf: *const c_void);
    }

    pub fn acquire() -> Result<u32, String> {
        unsafe {
            let kind = std::ffi::CString::new("PreventUserIdleSystemSleep").unwrap();
            let reason = std::ffi::CString::new("Pilot active agent run").unwrap();
            let cf_kind = CFStringCreateWithCString(
                std::ptr::null(),
                kind.as_ptr(),
                K_CF_STRING_ENCODING_UTF8,
            );
            let cf_reason = CFStringCreateWithCString(
                std::ptr::null(),
                reason.as_ptr(),
                K_CF_STRING_ENCODING_UTF8,
            );
            if cf_kind.is_null() || cf_reason.is_null() {
                if !cf_kind.is_null() {
                    CFRelease(cf_kind);
                }
                if !cf_reason.is_null() {
                    CFRelease(cf_reason);
                }
                return Err("CFStringCreateWithCString failed".to_string());
            }
            let mut id: IOPMAssertionID = 0;
            let rc = IOPMAssertionCreateWithName(
                cf_kind,
                K_IOPM_ASSERTION_LEVEL_ON,
                cf_reason,
                &mut id,
            );
            CFRelease(cf_kind);
            CFRelease(cf_reason);
            if rc == 0 {
                Ok(id)
            } else {
                Err(format!("IOPMAssertionCreateWithName returned {rc}"))
            }
        }
    }

    pub fn release(id: u32) {
        unsafe {
            let _ = IOPMAssertionRelease(id);
        }
    }
}

fn is_hold_alive(hold: &mut AwakeHold) -> bool {
    #[cfg(target_os = "linux")]
    {
        if let Some(child) = hold.child.as_mut() {
            return matches!(child.try_wait(), Ok(None));
        }
        return false;
    }
    #[cfg(target_os = "windows")]
    {
        return hold.holder_thread.as_ref().is_some_and(|t| !t.is_finished());
    }
    #[cfg(target_os = "macos")]
    {
        hold.ref_count > 0
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux", target_os = "windows")))]
    {
        let _ = hold;
        false
    }
}

fn release_hold(#[allow(unused_mut)] mut hold: AwakeHold) -> &'static str {
    let backend = hold.backend;
    #[cfg(target_os = "macos")]
    {
        macos_awake::release(hold.assertion_id);
    }
    #[cfg(target_os = "windows")]
    {
        if let Some(tx) = hold.stop_tx.take() {
            let _ = tx.send(());
        }
        if let Some(handle) = hold.holder_thread.take() {
            let _ = handle.join();
        }
    }
    #[cfg(target_os = "linux")]
    {
        if let Some(mut child) = hold.child.take() {
            let _ = child.stdin.take();
            let _ = child.kill();
            let _ = child.wait();
        }
    }
    backend
}

pub fn awake_status() -> AwakeStatus {
    let Ok(mut guard) = AWAKE_GUARD.lock() else {
        return AwakeStatus {
            active: false,
            backend: "none".to_string(),
        };
    };
    if let Some(hold) = guard.as_mut() {
        if is_hold_alive(hold) {
            return AwakeStatus {
                active: true,
                backend: hold.backend.to_string(),
            };
        }
        if let Some(dead) = guard.take() {
            release_hold(dead);
        }
    }
    AwakeStatus {
        active: false,
        backend: "none".to_string(),
    }
}

pub fn acquire_awake() -> Result<AwakeStatus, String> {
    let mut guard = AWAKE_GUARD
        .lock()
        .map_err(|_| "awake lock poisoned".to_string())?;
    if let Some(existing) = guard.as_mut() {
        if is_hold_alive(existing) {
            existing.ref_count = existing.ref_count.saturating_add(1);
            return Ok(AwakeStatus {
                active: true,
                backend: existing.backend.to_string(),
            });
        }
        if let Some(dead) = guard.take() {
            release_hold(dead);
        }
    }

    #[cfg(target_os = "macos")]
    {
        let id = macos_awake::acquire()?;
        *guard = Some(AwakeHold {
            ref_count: 1,
            assertion_id: id,
            backend: "macos-iokit",
        });
        return Ok(AwakeStatus {
            active: true,
            backend: "macos-iokit".to_string(),
        });
    }

    #[cfg(target_os = "windows")]
    {
        use std::sync::mpsc;
        use std::time::Duration;
        use windows_sys::Win32::System::Power::{
            SetThreadExecutionState, ES_CONTINUOUS, ES_SYSTEM_REQUIRED,
        };
        // SetThreadExecutionState is thread-local: hold and release on one dedicated thread.
        let (ready_tx, ready_rx) = mpsc::channel::<Result<(), String>>();
        let (stop_tx, stop_rx) = mpsc::channel::<()>();
        let handle = std::thread::Builder::new()
            .name("pilot-win-awake".to_string())
            .spawn(move || {
                let prev = unsafe { SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED) };
                if prev == 0 {
                    let _ = ready_tx.send(Err("SetThreadExecutionState failed".to_string()));
                    return;
                }
                let _ = ready_tx.send(Ok(()));
                let _ = stop_rx.recv();
                unsafe {
                    let _ = SetThreadExecutionState(ES_CONTINUOUS);
                }
            })
            .map_err(|e| format!("Failed to spawn Windows awake thread: {e}"))?;

        match ready_rx.recv_timeout(Duration::from_secs(5)) {
            Ok(Ok(())) => {
                *guard = Some(AwakeHold {
                    ref_count: 1,
                    stop_tx: Some(stop_tx),
                    holder_thread: Some(handle),
                    backend: "windows-kernel32",
                });
                return Ok(AwakeStatus {
                    active: true,
                    backend: "windows-kernel32".to_string(),
                });
            }
            Ok(Err(e)) => {
                let _ = handle.join();
                return Err(e);
            }
            Err(_) => {
                let _ = stop_tx.send(());
                return Err("Windows awake thread exited prematurely or timed out".to_string());
            }
        }
    }

    #[cfg(target_os = "linux")]
    {
        use std::process::{Command, Stdio};
        let mut child = Command::new("systemd-inhibit")
            .args([
                "--what=idle",
                "--mode=block",
                "--who=Pilot",
                "--why=Pilot active agent run",
                "cat",
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|e| format!("systemd-inhibit unavailable: {e}"))?;
        if !matches!(child.try_wait(), Ok(None)) {
            let _ = child.kill();
            let _ = child.wait();
            return Err("systemd-inhibit exited immediately".to_string());
        }
        *guard = Some(AwakeHold {
            ref_count: 1,
            child: Some(child),
            backend: "linux-systemd-inhibit",
        });
        return Ok(AwakeStatus {
            active: true,
            backend: "linux-systemd-inhibit".to_string(),
        });
    }

    #[allow(unreachable_code)]
    Err("Unsupported OS for awake guard".to_string())
}

pub fn release_awake() -> AwakeStatus {
    let Ok(mut guard) = AWAKE_GUARD.lock() else {
        return AwakeStatus {
            active: false,
            backend: "none".to_string(),
        };
    };
    if let Some(existing) = guard.as_mut() {
        if existing.ref_count > 1 && is_hold_alive(existing) {
            existing.ref_count -= 1;
            return AwakeStatus {
                active: true,
                backend: existing.backend.to_string(),
            };
        }
    }
    if let Some(hold) = guard.take() {
        let backend = release_hold(hold);
        return AwakeStatus {
            active: false,
            backend: backend.to_string(),
        };
    }
    AwakeStatus {
        active: false,
        backend: "none".to_string(),
    }
}

pub fn inspect_port(port: u16) -> PortOccupantInfo {
    if port == 0 {
        return PortOccupantInfo {
            found: false,
            port,
            pid: 0,
            process_name: String::new(),
        };
    }
    #[cfg(target_os = "macos")]
    if let Some((pid, name)) = macos_port::find_listener(port) {
        return PortOccupantInfo {
            found: true,
            port,
            pid,
            process_name: name,
        };
    }

    #[cfg(target_os = "linux")]
    if let Some((pid, name)) = linux_port::find_listener(port) {
        return PortOccupantInfo {
            found: true,
            port,
            pid,
            process_name: name,
        };
    }

    #[cfg(target_os = "windows")]
    if let Some((pid, name)) = windows_port::find_listener(port) {
        return PortOccupantInfo {
            found: true,
            port,
            pid,
            process_name: name,
        };
    }

    PortOccupantInfo {
        found: false,
        port,
        pid: 0,
        process_name: String::new(),
    }
}

#[cfg(target_os = "macos")]
mod macos_port {
    use std::ffi::CStr;

    extern "C" {
        fn pilot_macos_find_tcp_listener(
            port: u16,
            out_pid: *mut i32,
            out_name: *mut std::ffi::c_char,
            out_name_len: usize,
        ) -> i32;
    }

    pub fn find_listener(port: u16) -> Option<(u64, String)> {
        let mut pid: i32 = 0;
        let mut name_buf = [0 as std::ffi::c_char; 256];
        let found = unsafe {
            pilot_macos_find_tcp_listener(port, &mut pid, name_buf.as_mut_ptr(), name_buf.len())
        };
        if found != 0 && pid > 0 {
            let name = unsafe { CStr::from_ptr(name_buf.as_ptr()) }
                .to_str()
                .unwrap_or("unknown")
                .trim()
                .to_string();
            Some((
                pid as u64,
                if name.is_empty() {
                    "unknown".to_string()
                } else {
                    name
                },
            ))
        } else {
            None
        }
    }
}

#[cfg(target_os = "linux")]
mod linux_port {
    use std::collections::HashSet;
    use std::fs;

    fn listening_inodes(path: &str, port: u16) -> HashSet<String> {
        let mut inodes = HashSet::new();
        let Ok(text) = fs::read_to_string(path) else {
            return inodes;
        };
        let port_hex = format!("{port:04X}");
        for line in text.lines().skip(1) {
            let cols: Vec<&str> = line.split_whitespace().collect();
            if cols.len() < 10 || cols[3] != "0A" {
                continue;
            }
            if let Some((_, phex)) = cols[1].rsplit_once(':') {
                if phex.eq_ignore_ascii_case(&port_hex) && cols[9] != "0" {
                    inodes.insert(cols[9].to_string());
                }
            }
        }
        inodes
    }

    pub fn find_listener(port: u16) -> Option<(u64, String)> {
        let mut inodes = listening_inodes("/proc/net/tcp", port);
        inodes.extend(listening_inodes("/proc/net/tcp6", port));
        if inodes.is_empty() {
            return None;
        }
        let Ok(entries) = fs::read_dir("/proc") else {
            return None;
        };
        for entry in entries.flatten() {
            let name = entry.file_name();
            let Some(pid_str) = name.to_str() else {
                continue;
            };
            let Ok(pid) = pid_str.parse::<u64>() else {
                continue;
            };
            if pid <= 1 {
                continue;
            }
            let Ok(fds) = fs::read_dir(entry.path().join("fd")) else {
                continue;
            };
            for fd in fds.flatten() {
                let Ok(link) = fs::read_link(fd.path()) else {
                    continue;
                };
                let link_str = link.to_string_lossy();
                if let Some(inode) = link_str
                    .strip_prefix("socket:[")
                    .and_then(|s| s.strip_suffix(']'))
                {
                    if inodes.contains(inode) {
                        let proc_name = fs::read_to_string(entry.path().join("comm"))
                            .unwrap_or_else(|_| "unknown".to_string())
                            .trim()
                            .to_string();
                        return Some((pid, proc_name));
                    }
                }
            }
        }
        None
    }
}

#[cfg(target_os = "windows")]
mod windows_port {
    use windows_sys::Win32::Foundation::{CloseHandle, ERROR_INSUFFICIENT_BUFFER, NO_ERROR};
    use windows_sys::Win32::NetworkManagement::IpHelper::{
        GetExtendedTcpTable, MIB_TCP6TABLE_OWNER_PID, MIB_TCPTABLE_OWNER_PID,
        MIB_TCP_STATE_LISTEN, TCP_TABLE_OWNER_PID_LISTENER,
    };
    use windows_sys::Win32::Networking::WinSock::{AF_INET, AF_INET6};
    use windows_sys::Win32::System::Threading::{
        OpenProcess, QueryFullProcessImageNameW, PROCESS_QUERY_LIMITED_INFORMATION,
    };

    fn process_name(pid: u32) -> String {
        unsafe {
            let handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
            if handle.is_null() {
                return "unknown".to_string();
            }
            let mut buf = [0u16; 520];
            let mut len = buf.len() as u32;
            let ok = QueryFullProcessImageNameW(handle, 0, buf.as_mut_ptr(), &mut len);
            CloseHandle(handle);
            if ok != 0 && len > 0 {
                let full = String::from_utf16_lossy(&buf[..len as usize]);
                std::path::Path::new(&full)
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("unknown")
                    .to_string()
            } else {
                "unknown".to_string()
            }
        }
    }

    fn fetch_tcp_table(family: u32) -> Option<Vec<u32>> {
        let mut size: u32 = 0;
        let rc = unsafe {
            GetExtendedTcpTable(
                std::ptr::null_mut(),
                &mut size,
                0,
                family,
                TCP_TABLE_OWNER_PID_LISTENER,
                0,
            )
        };
        if rc != ERROR_INSUFFICIENT_BUFFER || size == 0 {
            return None;
        }
        // Allocate u32-aligned buffer so casting to MIB_TCP[6]TABLE_OWNER_PID is always aligned.
        let mut alloc_bytes = size.saturating_add(4096);
        for _ in 0..2 {
            let mut buf = vec![0u32; (alloc_bytes as usize).div_ceil(4)];
            let mut out_size = (buf.len() * 4) as u32;
            let status = unsafe {
                GetExtendedTcpTable(
                    buf.as_mut_ptr().cast(),
                    &mut out_size,
                    0,
                    family,
                    TCP_TABLE_OWNER_PID_LISTENER,
                    0,
                )
            };
            if status == NO_ERROR {
                return Some(buf);
            }
            if status == ERROR_INSUFFICIENT_BUFFER && out_size > alloc_bytes {
                alloc_bytes = out_size.saturating_add(4096);
            } else {
                break;
            }
        }
        None
    }

    pub fn find_listener(port: u16) -> Option<(u64, String)> {
        let target_be = port.to_be() as u32;
        if let Some(buf) = fetch_tcp_table(AF_INET as u32) {
            let byte_len = buf.len() * 4;
            if byte_len >= std::mem::size_of::<MIB_TCPTABLE_OWNER_PID>() {
                unsafe {
                    let table = &*(buf.as_ptr() as *const MIB_TCPTABLE_OWNER_PID);
                    let count = table.dwNumEntries as usize;
                    let row_size = std::mem::size_of_val(&table.table[0]);
                    let needed = count
                        .checked_mul(row_size)
                        .and_then(|n| n.checked_add(std::mem::size_of::<u32>()));
                    if needed.is_some_and(|n| n <= byte_len) {
                        let rows = std::slice::from_raw_parts(table.table.as_ptr(), count);
                        for row in rows {
                            if row.dwOwningPid > 0
                                && row.dwState == MIB_TCP_STATE_LISTEN as u32
                                && (row.dwLocalPort & 0xFFFF) == target_be
                            {
                                return Some((row.dwOwningPid as u64, process_name(row.dwOwningPid)));
                            }
                        }
                    }
                }
            }
        }
        if let Some(buf) = fetch_tcp_table(AF_INET6 as u32) {
            let byte_len = buf.len() * 4;
            if byte_len >= std::mem::size_of::<MIB_TCP6TABLE_OWNER_PID>() {
                unsafe {
                    let table = &*(buf.as_ptr() as *const MIB_TCP6TABLE_OWNER_PID);
                    let count = table.dwNumEntries as usize;
                    let row_size = std::mem::size_of_val(&table.table[0]);
                    let needed = count
                        .checked_mul(row_size)
                        .and_then(|n| n.checked_add(std::mem::size_of::<u32>()));
                    if needed.is_some_and(|n| n <= byte_len) {
                        let rows = std::slice::from_raw_parts(table.table.as_ptr(), count);
                        for row in rows {
                            if row.dwOwningPid > 0
                                && row.dwState == MIB_TCP_STATE_LISTEN as u32
                                && (row.dwLocalPort & 0xFFFF) == target_be
                            {
                                return Some((row.dwOwningPid as u64, process_name(row.dwOwningPid)));
                            }
                        }
                    }
                }
            }
        }
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    #[test]
    fn acquires_refcounted_and_releases_awake() {
        if let Ok(first) = acquire_awake() {
            assert!(first.active);
            let second = acquire_awake().unwrap();
            assert!(second.active);
            assert!(awake_status().active);
            // First release decrements refcount from 2 -> 1, still active
            assert!(release_awake().active);
            // Second release drops to 0, releases OS assertion
            assert!(!release_awake().active);
            assert!(!awake_status().active);
            // Extra release is idempotent and never underflows
            assert!(!release_awake().active);
        }
    }

    #[test]
    fn inspects_bound_local_tcp_port() {
        assert!(!inspect_port(0).found);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let info = inspect_port(port);
        assert!(info.found, "expected native port inspector to detect listener on port {port}");
        assert_eq!(info.pid, std::process::id() as u64);
        drop(listener);
    }

    #[cfg(unix)]
    #[test]
    fn signals_child_process_directly_and_refuses_self_pid() {
        let self_res = signal_process(&SignalProcessRequest {
            pid: std::process::id() as u64,
            signal: "TERM".to_string(),
            group_if_leader: true,
            only_if_group_leader: false,
        });
        assert!(self_res.supported);
        assert!(!self_res.delivered, "must never signal own process");

        // Reject invalid PIDs (0, 1) and unsupported signal names
        for (pid, sig) in [(0, "TERM"), (1, "KILL"), (999_999, "USR1")] {
            let r = signal_process(&SignalProcessRequest {
                pid,
                signal: sig.to_string(),
                group_if_leader: false,
                only_if_group_leader: false,
            });
            assert!(!r.delivered, "should reject pid={pid} sig={sig}");
        }

        let mut child = std::process::Command::new("/bin/sleep")
            .arg("30")
            .spawn()
            .expect("spawn sleep");

        // only_if_group_leader=true must NOT kill a child sharing our PGID even if group_if_leader=false
        let guarded = signal_process(&SignalProcessRequest {
            pid: child.id() as u64,
            signal: "TERM".to_string(),
            group_if_leader: false,
            only_if_group_leader: true,
        });
        assert!(!guarded.delivered, "only_if_group_leader must not kill non-leader child");

        let res = signal_process(&SignalProcessRequest {
            pid: child.id() as u64,
            signal: "TERM".to_string(),
            group_if_leader: false,
            only_if_group_leader: false,
        });
        assert!(res.supported);
        assert!(res.delivered);
        let status = child.wait().expect("wait child");
        assert!(!status.success());
    }
}
