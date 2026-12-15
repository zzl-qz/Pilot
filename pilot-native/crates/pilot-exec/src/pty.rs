use portable_pty::{native_pty_system, CommandBuilder, MasterPty, PtySize};
use std::io::{self, Read, Write};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::thread;

const FRAME_DATA: u8 = 0x01;
const FRAME_RESIZE: u8 = 0x02;
const FRAME_EOF: u8 = 0x03;

struct PtyArgs {
    framed: bool,
    cols: u16,
    rows: u16,
    cwd: Option<PathBuf>,
    command: Vec<String>,
}

fn parse_args(args: &[String]) -> Result<PtyArgs, String> {
    let mut framed = false;
    let mut cols: u16 = 120;
    let mut rows: u16 = 32;
    let mut cwd: Option<PathBuf> = None;
    let mut i = 0;

    while i < args.len() {
        match args[i].as_str() {
            "--framed" => {
                framed = true;
                i += 1;
            }
            "--raw" => {
                framed = false;
                i += 1;
            }
            "--cols" => {
                i += 1;
                let v = args.get(i).ok_or("--cols requires a value")?;
                cols = v
                    .parse::<u16>()
                    .map_err(|_| format!("Invalid --cols: {v}"))?
                    .clamp(20, 400);
                i += 1;
            }
            "--rows" => {
                i += 1;
                let v = args.get(i).ok_or("--rows requires a value")?;
                rows = v
                    .parse::<u16>()
                    .map_err(|_| format!("Invalid --rows: {v}"))?
                    .clamp(5, 200);
                i += 1;
            }
            "--cwd" => {
                i += 1;
                let v = args.get(i).ok_or("--cwd requires a value")?;
                cwd = Some(PathBuf::from(v));
                i += 1;
            }
            "--" => {
                i += 1;
                break;
            }
            other if other.starts_with('-') => {
                return Err(format!("Unknown pty option: {other}"));
            }
            _ => break,
        }
    }

    let command = args[i..].to_vec();
    if command.is_empty() {
        return Err("Missing command after --".to_string());
    }
    Ok(PtyArgs {
        framed,
        cols,
        rows,
        cwd,
        command,
    })
}

#[cfg(target_os = "windows")]
struct WinJobGuard {
    handle: windows_sys::Win32::Foundation::HANDLE,
}

#[cfg(target_os = "windows")]
impl WinJobGuard {
    fn attach(pid: Option<u32>) -> Option<Self> {
        use windows_sys::Win32::Foundation::{CloseHandle, INVALID_HANDLE_VALUE};
        use windows_sys::Win32::System::JobObjects::{
            AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation,
            SetInformationJobObject, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
            JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
        };
        use windows_sys::Win32::System::Threading::{
            OpenProcess, PROCESS_SET_QUOTA, PROCESS_TERMINATE,
        };

        let pid = pid?;
        unsafe {
            let job = CreateJobObjectW(std::ptr::null(), std::ptr::null());
            if job.is_null() || job == INVALID_HANDLE_VALUE {
                return None;
            }
            let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = std::mem::zeroed();
            info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            SetInformationJobObject(
                job,
                JobObjectExtendedLimitInformation,
                (&info as *const JOBOBJECT_EXTENDED_LIMIT_INFORMATION).cast(),
                std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
            );
            let proc = OpenProcess(PROCESS_SET_QUOTA | PROCESS_TERMINATE, 0, pid);
            if !proc.is_null() {
                let _ = AssignProcessToJobObject(job, proc);
                CloseHandle(proc);
            }
            Some(Self { handle: job })
        }
    }
}

#[cfg(target_os = "windows")]
impl Drop for WinJobGuard {
    fn drop(&mut self) {
        unsafe {
            windows_sys::Win32::Foundation::CloseHandle(self.handle);
        }
    }
}

pub fn run(args: &[String]) -> u8 {
    let parsed = match parse_args(args) {
        Ok(p) => p,
        Err(e) => {
            eprintln!("pilot-exec pty: {e}");
            return 2;
        }
    };

    let pty_system = native_pty_system();
    let pair = match pty_system.openpty(PtySize {
        rows: parsed.rows,
        cols: parsed.cols,
        pixel_width: 0,
        pixel_height: 0,
    }) {
        Ok(pair) => pair,
        Err(e) => {
            eprintln!("pilot-exec pty: failed to open PTY: {e}");
            return 126;
        }
    };

    let mut cmd = CommandBuilder::new(&parsed.command[0]);
    for arg in &parsed.command[1..] {
        cmd.arg(arg);
    }
    if let Some(dir) = &parsed.cwd {
        cmd.cwd(dir);
    }

    let mut child = match pair.slave.spawn_command(cmd) {
        Ok(child) => child,
        Err(e) => {
            eprintln!("pilot-exec pty: failed to spawn {}: {e}", parsed.command[0]);
            return 127;
        }
    };
    drop(pair.slave);

    #[cfg(target_os = "windows")]
    let _job_guard = WinJobGuard::attach(child.process_id());

    let mut reader = match pair.master.try_clone_reader() {
        Ok(r) => r,
        Err(e) => {
            eprintln!("pilot-exec pty: failed to clone reader: {e}");
            let _ = child.kill();
            return 126;
        }
    };

    let writer: Arc<Mutex<Option<Box<dyn Write + Send>>>> = match pair.master.take_writer() {
        Ok(w) => Arc::new(Mutex::new(Some(w))),
        Err(e) => {
            eprintln!("pilot-exec pty: failed to take writer: {e}");
            let _ = child.kill();
            return 126;
        }
    };

    let master: Arc<Mutex<Option<Box<dyn MasterPty + Send>>>> =
        Arc::new(Mutex::new(Some(pair.master)));

    // Pump PTY master -> stdout
    let out_thread = thread::spawn(move || {
        let mut stdout = io::stdout().lock();
        let mut buf = [0u8; 8192];
        loop {
            match reader.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    if stdout.write_all(&buf[..n]).is_err() {
                        break;
                    }
                    let _ = stdout.flush();
                }
            }
        }
    });

    // Pump stdin -> PTY master (raw or binary-framed with instant resize)
    let writer_in = Arc::clone(&writer);
    let master_in = Arc::clone(&master);
    let framed = parsed.framed;
    let _in_thread = thread::spawn(move || {
        let mut stdin = io::stdin().lock();
        if framed {
            pump_framed_stdin(&mut stdin, &writer_in, &master_in);
        } else {
            pump_raw_stdin(&mut stdin, &writer_in);
        }
    });

    let status = child.wait();

    // Explicitly close PTY master/writer handles BEFORE waiting for output drain so a grandchild
    // or blocked reader cannot deadlock exit.
    if let Ok(mut w) = writer.lock() {
        let _ = w.take();
    }
    if let Ok(mut m) = master.lock() {
        let _ = m.take();
    }
    let _ = out_thread.join();

    match status {
        Ok(exit) => exit.exit_code().min(255) as u8,
        Err(_) => 1,
    }
}

fn pump_raw_stdin(stdin: &mut impl Read, writer: &Arc<Mutex<Option<Box<dyn Write + Send>>>>) {
    let mut buf = [0u8; 4096];
    loop {
        match stdin.read(&mut buf) {
            Ok(0) | Err(_) => break,
            Ok(n) => {
                if let Ok(mut guard) = writer.lock() {
                    let Some(w) = guard.as_mut() else {
                        break;
                    };
                    if w.write_all(&buf[..n]).is_err() {
                        break;
                    }
                    let _ = w.flush();
                }
            }
        }
    }
}

fn pump_framed_stdin(
    stdin: &mut impl Read,
    writer: &Arc<Mutex<Option<Box<dyn Write + Send>>>>,
    master: &Arc<Mutex<Option<Box<dyn MasterPty + Send>>>>,
) {
    let mut tag = [0u8; 1];
    loop {
        if stdin.read_exact(&mut tag).is_err() {
            break;
        }
        match tag[0] {
            FRAME_DATA => {
                let mut len_buf = [0u8; 4];
                if stdin.read_exact(&mut len_buf).is_err() {
                    break;
                }
                let len = u32::from_be_bytes(len_buf) as usize;
                if len > 4 * 1024 * 1024 {
                    break;
                }
                let mut data = vec![0u8; len];
                if stdin.read_exact(&mut data).is_err() {
                    break;
                }
                if let Ok(mut guard) = writer.lock() {
                    let Some(w) = guard.as_mut() else {
                        break;
                    };
                    if w.write_all(&data).is_err() {
                        break;
                    }
                    let _ = w.flush();
                }
            }
            FRAME_RESIZE => {
                let mut sz = [0u8; 4];
                if stdin.read_exact(&mut sz).is_err() {
                    break;
                }
                let cols = u16::from_be_bytes([sz[0], sz[1]]).clamp(20, 400);
                let rows = u16::from_be_bytes([sz[2], sz[3]]).clamp(5, 200);
                if let Ok(mut guard) = master.lock() {
                    if let Some(m) = guard.as_mut() {
                        let _ = m.resize(PtySize {
                            rows,
                            cols,
                            pixel_width: 0,
                            pixel_height: 0,
                        });
                    }
                }
            }
            FRAME_EOF => break,
            _ => break,
        }
    }
}
