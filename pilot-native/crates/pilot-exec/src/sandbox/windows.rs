use super::SandboxConfig;
use std::ffi::OsStr;
use std::os::windows::ffi::OsStrExt;
use std::path::Path;
use windows_sys::Win32::Foundation::{CloseHandle, GetLastError, HANDLE, INVALID_HANDLE_VALUE, LUID};
use windows_sys::Win32::Security::Authorization::{
    GetNamedSecurityInfoW, SetEntriesInAclW, SetNamedSecurityInfoW, DENY_ACCESS, EXPLICIT_ACCESS_W,
    GRANT_ACCESS, SE_FILE_OBJECT, TRUSTEE_IS_SID, TRUSTEE_IS_UNKNOWN, TRUSTEE_W,
};
use windows_sys::Win32::Security::{
    AllocateAndInitializeSid, CreateRestrictedToken, FreeSid, GetTokenInformation, TokenGroups,
    ACL, DACL_SECURITY_INFORMATION, DISABLE_MAX_PRIVILEGE, LUA_TOKEN, PSECURITY_DESCRIPTOR, PSID,
    SID_AND_ATTRIBUTES, SID_IDENTIFIER_AUTHORITY, TOKEN_ALL_ACCESS, TOKEN_GROUPS,
    WRITE_RESTRICTED,
};
use windows_sys::Win32::Storage::FileSystem::{
    FILE_GENERIC_WRITE, SUB_CONTAINERS_AND_OBJECTS_INHERIT,
};
use windows_sys::Win32::System::JobObjects::{
    AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation,
    SetInformationJobObject, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
    JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
};
use windows_sys::Win32::System::Memory::LocalFree;
use windows_sys::Win32::System::Threading::{
    CreateProcessAsUserW, GetCurrentProcess, GetExitCodeProcess, OpenProcessToken, ResumeThread,
    TerminateProcess, WaitForSingleObject, CREATE_SUSPENDED, CREATE_UNICODE_ENVIRONMENT, INFINITE,
    PROCESS_INFORMATION, STARTUPINFOW,
};

const SECURITY_NT_AUTHORITY: SID_IDENTIFIER_AUTHORITY = SID_IDENTIFIER_AUTHORITY {
    Value: [0, 0, 0, 0, 0, 5],
};

/// Matches `pilot-sandbox.c` `PILOT_GRANT_MASK`: read/write/execute/delete without `WRITE_DAC` or `WRITE_OWNER`.
const PILOT_GRANT_MASK: u32 = 0x0013_01BF;

fn to_wide(s: &OsStr) -> Vec<u16> {
    s.encode_wide().chain(std::iter::once(0)).collect()
}

fn fnv_mix(wide: &[u16], seed: u32) -> u32 {
    let mut hash = 2_166_136_261u32 ^ seed;
    for &ch in wide {
        if ch == 0 {
            break;
        }
        hash = (hash ^ (ch & 0xFF) as u32).wrapping_mul(16_777_619);
        hash = (hash ^ ((ch >> 8) & 0xFF) as u32).wrapping_mul(16_777_619);
    }
    hash & 0x7FFF_FFFF
}

unsafe fn workspace_capability_sid(ws: &Path) -> PSID {
    let wide = to_wide(ws.as_os_str());
    let mut sid: PSID = std::ptr::null_mut();
    let ok = AllocateAndInitializeSid(
        &SECURITY_NT_AUTHORITY,
        5,
        fnv_mix(&wide, 0),
        fnv_mix(&wide, 1),
        fnv_mix(&wide, 2),
        fnv_mix(&wide, 3),
        0x0050_4C54,
        0,
        0,
        0,
        &mut sid,
    );
    if ok != 0 {
        sid
    } else {
        std::ptr::null_mut()
    }
}

unsafe fn create_write_restricted_token(cap_sid: PSID) -> Result<HANDLE, u32> {
    let mut cur_token: HANDLE = std::ptr::null_mut();
    if OpenProcessToken(GetCurrentProcess(), TOKEN_ALL_ACCESS, &mut cur_token) == 0 {
        return Err(GetLastError());
    }

    let mut restrict_sids = vec![SID_AND_ATTRIBUTES {
        Sid: cap_sid,
        Attributes: 0,
    }];

    // Include logon SID so early process init succeeds without 0xC0000142.
    let mut needed = 0u32;
    GetTokenInformation(cur_token, TokenGroups, std::ptr::null_mut(), 0, &mut needed);
    let mut group_buf = vec![0u8; needed as usize];
    if needed > 0
        && GetTokenInformation(
            cur_token,
            TokenGroups,
            group_buf.as_mut_ptr().cast(),
            needed,
            &mut needed,
        ) != 0
    {
        let groups = &*(group_buf.as_ptr() as *const TOKEN_GROUPS);
        let slice = std::slice::from_raw_parts(groups.Groups.as_ptr(), groups.GroupCount as usize);
        for g in slice {
            // SE_GROUP_LOGON_ID = 0xC0000000
            if (g.Attributes & 0xC000_0000) == 0xC000_0000 {
                restrict_sids.push(SID_AND_ATTRIBUTES {
                    Sid: g.Sid,
                    Attributes: 0,
                });
            }
        }
    }

    let mut restricted: HANDLE = std::ptr::null_mut();
    let ok = CreateRestrictedToken(
        cur_token,
        DISABLE_MAX_PRIVILEGE | LUA_TOKEN | WRITE_RESTRICTED,
        0,
        std::ptr::null(),
        0,
        std::ptr::null::<LUID>(),
        restrict_sids.len() as u32,
        restrict_sids.as_ptr(),
        &mut restricted,
    );
    let err = GetLastError();
    CloseHandle(cur_token);
    if ok == 0 {
        Err(err)
    } else {
        Ok(restricted)
    }
}

/// Merges a single ACE into the path's EXISTING DACL (never passes NULL OldAcl) and fails closed on error.
unsafe fn merge_ace(path: &Path, sid: PSID, grant: bool) -> Result<(), u32> {
    if !path.exists() {
        return Ok(());
    }
    let mut wide = to_wide(path.as_os_str());
    let mut existing_dacl: *mut ACL = std::ptr::null_mut();
    let mut sd: PSECURITY_DESCRIPTOR = std::ptr::null_mut();
    let get_rc = GetNamedSecurityInfoW(
        wide.as_ptr(),
        SE_FILE_OBJECT,
        DACL_SECURITY_INFORMATION,
        std::ptr::null_mut(),
        std::ptr::null_mut(),
        &mut existing_dacl,
        std::ptr::null_mut(),
        &mut sd,
    );
    if get_rc != 0 {
        return Err(get_rc);
    }

    let ea = EXPLICIT_ACCESS_W {
        grfAccessPermissions: if grant { PILOT_GRANT_MASK } else { FILE_GENERIC_WRITE },
        grfAccessMode: if grant { GRANT_ACCESS } else { DENY_ACCESS },
        grfInheritance: SUB_CONTAINERS_AND_OBJECTS_INHERIT,
        Trustee: TRUSTEE_W {
            pMultipleTrustee: std::ptr::null_mut(),
            MultipleTrusteeOperation: 0,
            TrusteeForm: TRUSTEE_IS_SID,
            TrusteeType: TRUSTEE_IS_UNKNOWN,
            ptstrName: sid.cast(),
        },
    };
    let mut new_acl: *mut ACL = std::ptr::null_mut();
    let merge_rc = SetEntriesInAclW(1, &ea, existing_dacl, &mut new_acl);
    if merge_rc != 0 || new_acl.is_null() {
        if !sd.is_null() {
            LocalFree(sd);
        }
        return Err(if merge_rc == 0 { 1 } else { merge_rc });
    }
    let set_rc = SetNamedSecurityInfoW(
        wide.as_mut_ptr(),
        SE_FILE_OBJECT,
        DACL_SECURITY_INFORMATION,
        std::ptr::null_mut(),
        std::ptr::null_mut(),
        new_acl,
        std::ptr::null_mut(),
    );
    LocalFree(new_acl.cast());
    if !sd.is_null() {
        LocalFree(sd);
    }
    if set_rc != 0 {
        return Err(set_rc);
    }
    Ok(())
}

fn quote_win_arg(arg: &str) -> String {
    if !arg.is_empty() && !arg.contains([' ', '\t', '"']) {
        return arg.to_string();
    }
    let mut out = String::with_capacity(arg.len() + 2);
    out.push('"');
    let mut backslashes = 0usize;
    for ch in arg.chars() {
        if ch == '\\' {
            backslashes += 1;
        } else if ch == '"' {
            for _ in 0..(backslashes * 2 + 1) {
                out.push('\\');
            }
            out.push('"');
            backslashes = 0;
        } else {
            for _ in 0..backslashes {
                out.push('\\');
            }
            backslashes = 0;
            out.push(ch);
        }
    }
    for _ in 0..(backslashes * 2) {
        out.push('\\');
    }
    out.push('"');
    out
}

/// Disabled by default until full real-machine Windows verification with Low Integrity Level
/// and `extend_default_dacl` parity against `pilot-sandbox.c` completes.
pub fn is_available() -> bool {
    if std::env::var("PILOT_WIN_NATIVE_SANDBOX_EXPERIMENTAL").ok().as_deref() != Some("1") {
        return false;
    }
    unsafe {
        let sid = workspace_capability_sid(Path::new("C:\\pilot-probe"));
        if sid.is_null() {
            return false;
        }
        let ok = match create_write_restricted_token(sid) {
            Ok(tok) => {
                CloseHandle(tok);
                true
            }
            Err(_) => false,
        };
        FreeSid(sid);
        ok
    }
}

pub fn exec_sandboxed(cfg: &SandboxConfig) -> u8 {
    if !is_available() {
        eprintln!(
            "pilot-exec sandbox: Windows sandbox runner requires pilot-sandbox.exe (or PILOT_WIN_NATIVE_SANDBOX_EXPERIMENTAL=1)"
        );
        return 127;
    }
    let ws = cfg.workspace.as_deref().unwrap_or_else(|| Path::new("."));

    unsafe {
        let cap_sid = workspace_capability_sid(ws);
        if cap_sid.is_null() {
            eprintln!("pilot-exec sandbox: failed to allocate capability SID");
            return 127;
        }

        if let Some(tmp) = &cfg.temp_dir {
            if let Err(e) = std::fs::create_dir_all(tmp) {
                FreeSid(cap_sid);
                eprintln!("pilot-exec sandbox: failed to create temp dir: {e}");
                return 127;
            }
            if let Err(code) = merge_ace(tmp, cap_sid, true) {
                FreeSid(cap_sid);
                eprintln!("pilot-exec sandbox: temp ACL merge failed (win32={code})");
                return 127;
            }
        }
        if !cfg.read_only {
            if let Err(code) = merge_ace(ws, cap_sid, true) {
                FreeSid(cap_sid);
                eprintln!("pilot-exec sandbox: workspace ACL merge failed (win32={code})");
                return 127;
            }
            for root in &cfg.writable {
                if let Err(code) = merge_ace(root, cap_sid, true) {
                    FreeSid(cap_sid);
                    eprintln!("pilot-exec sandbox: writable ACL merge failed (win32={code})");
                    return 127;
                }
            }
            for deny in &cfg.deny_write {
                if let Err(code) = merge_ace(deny, cap_sid, false) {
                    FreeSid(cap_sid);
                    eprintln!("pilot-exec sandbox: deny ACL merge failed (win32={code})");
                    return 127;
                }
            }
        }

        let token = match create_write_restricted_token(cap_sid) {
            Ok(t) => t,
            Err(code) => {
                FreeSid(cap_sid);
                eprintln!("pilot-exec sandbox: CreateRestrictedToken failed (win32={code})");
                return 127;
            }
        };

        let job = CreateJobObjectW(std::ptr::null(), std::ptr::null());
        if !job.is_null() && job != INVALID_HANDLE_VALUE {
            let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = std::mem::zeroed();
            info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            SetInformationJobObject(
                job,
                JobObjectExtendedLimitInformation,
                (&info as *const JOBOBJECT_EXTENDED_LIMIT_INFORMATION).cast(),
                std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
            );
        }

        let cmdline = cfg
            .command
            .iter()
            .map(|a| quote_win_arg(a))
            .collect::<Vec<_>>()
            .join(" ");
        let mut cmd_wide = to_wide(OsStr::new(&cmdline));
        let workdir_wide = cfg
            .workdir
            .as_deref()
            .or(cfg.workspace.as_deref())
            .map(|p| to_wide(p.as_os_str()));

        let mut si: STARTUPINFOW = std::mem::zeroed();
        si.cb = std::mem::size_of::<STARTUPINFOW>() as u32;
        let mut pi: PROCESS_INFORMATION = std::mem::zeroed();

        let created = CreateProcessAsUserW(
            token,
            std::ptr::null(),
            cmd_wide.as_mut_ptr(),
            std::ptr::null(),
            std::ptr::null(),
            1,
            CREATE_UNICODE_ENVIRONMENT | CREATE_SUSPENDED,
            std::ptr::null(),
            workdir_wide.as_ref().map_or(std::ptr::null(), |w| w.as_ptr()),
            &si,
            &mut pi,
        );

        CloseHandle(token);
        FreeSid(cap_sid);

        if created == 0 {
            let err = GetLastError();
            if !job.is_null() {
                CloseHandle(job);
            }
            eprintln!("pilot-exec sandbox: CreateProcessAsUserW failed (win32={err})");
            return 127;
        }

        if !job.is_null() && job != INVALID_HANDLE_VALUE {
            if AssignProcessToJobObject(job, pi.hProcess) == 0 {
                TerminateProcess(pi.hProcess, 127);
                CloseHandle(pi.hThread);
                CloseHandle(pi.hProcess);
                CloseHandle(job);
                eprintln!("pilot-exec sandbox: AssignProcessToJobObject failed");
                return 127;
            }
        }
        ResumeThread(pi.hThread);

        WaitForSingleObject(pi.hProcess, INFINITE);
        let mut exit_code: u32 = 1;
        GetExitCodeProcess(pi.hProcess, &mut exit_code);
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
        if !job.is_null() && job != INVALID_HANDLE_VALUE {
            CloseHandle(job);
        }
        exit_code.min(255) as u8
    }
}
