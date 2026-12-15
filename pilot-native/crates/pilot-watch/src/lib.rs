use notify::{Event, EventKind, RecommendedWatcher, RecursiveMode, Watcher};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeSet, HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

const MAX_PENDING_PATHS: usize = 4096;
const MAX_ACTIVE_WATCHERS: usize = 64;
#[cfg(target_os = "linux")]
const MAX_LINUX_WATCHED_DIRS: usize = 2048;

const SKIPPED_SEGMENTS: &[&str] = &[
    ".git",
    "node_modules",
    "target",
    "build",
    "dist",
    "out",
    ".gradle",
    ".idea",
    ".vscode",
    ".venv",
    "venv",
    "__pycache__",
    ".pilot",
    ".pilot-eval",
    ".pilot-maintenance",
    ".next",
    ".nuxt",
    ".turbo",
    ".cache",
];

#[derive(Debug, Clone, Deserialize)]
pub struct WatchStartRequest {
    pub root: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct WatchStartResponse {
    pub handle_id: u64,
}

#[derive(Debug, Clone, Deserialize)]
pub struct WatchHandleRequest {
    pub handle_id: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct WatchDrainResponse {
    pub active: bool,
    pub overflowed: bool,
    pub changed_paths: Vec<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct WatchStopResponse {
    pub stopped: bool,
}

struct PendingState {
    changed: BTreeSet<String>,
    overflowed: bool,
}

struct WatchEntry {
    _watcher: RecommendedWatcher,
    pending: Arc<Mutex<PendingState>>,
}

struct WatchRegistry {
    next_id: AtomicU64,
    state: Mutex<RegistryState>,
}

struct RegistryState {
    watchers: HashMap<u64, WatchEntry>,
    order: VecDeque<u64>,
}

fn registry() -> &'static WatchRegistry {
    static REGISTRY: OnceLock<WatchRegistry> = OnceLock::new();
    REGISTRY.get_or_init(|| WatchRegistry {
        next_id: AtomicU64::new(1),
        state: Mutex::new(RegistryState {
            watchers: HashMap::new(),
            order: VecDeque::new(),
        }),
    })
}

/// Strips Windows verbatim prefixes (`\\?\` / `\\?\UNC\`) so `strip_prefix` matches
/// regardless of whether `canonicalize` or the OS file-watch backend added the prefix.
fn strip_verbatim_prefix(path: &Path) -> PathBuf {
    let raw = path.to_string_lossy();
    if let Some(unc) = raw.strip_prefix(r"\\?\UNC\") {
        return PathBuf::from(format!(r"\\{unc}"));
    }
    if let Some(plain) = raw.strip_prefix(r"\\?\") {
        return PathBuf::from(plain);
    }
    path.to_path_buf()
}

fn relative_event_path(root: &Path, path: &Path) -> Option<PathBuf> {
    if let Ok(rel) = path.strip_prefix(root) {
        return Some(rel.to_path_buf());
    }
    let clean_root = strip_verbatim_prefix(root);
    let clean_path = strip_verbatim_prefix(path);
    clean_path.strip_prefix(&clean_root).ok().map(Path::to_path_buf)
}

fn is_skipped_rel(rel: &Path) -> bool {
    for comp in rel.components() {
        if let Some(seg) = comp.as_os_str().to_str() {
            if SKIPPED_SEGMENTS.contains(&seg) {
                return true;
            }
        }
    }
    false
}

fn record_event(root: &Path, pending: &Mutex<PendingState>, event: Result<Event, notify::Error>) {
    let Ok(mut state) = pending.lock() else {
        return;
    };
    match event {
        Ok(ev) => {
            if matches!(ev.kind, EventKind::Access(_)) {
                return;
            }
            if ev.need_rescan() {
                state.overflowed = true;
                return;
            }
            for path in ev.paths {
                let Some(rel) = relative_event_path(root, &path) else {
                    continue;
                };
                if rel.as_os_str().is_empty() || is_skipped_rel(&rel) {
                    continue;
                }
                if state.changed.len() >= MAX_PENDING_PATHS {
                    state.overflowed = true;
                    return;
                }
                state
                    .changed
                    .insert(rel.to_string_lossy().replace('\\', "/"));
            }
        }
        Err(_) => {
            state.overflowed = true;
        }
    }
}

#[cfg(target_os = "linux")]
fn attach_watches(watcher: &mut RecommendedWatcher, root: &Path) -> Result<bool, String> {
    let mut stack = vec![root.to_path_buf()];
    let mut watched = 0usize;
    let mut overflowed = false;
    while let Some(dir) = stack.pop() {
        if watched >= MAX_LINUX_WATCHED_DIRS {
            overflowed = true;
            break;
        }
        if let Err(e) = watcher.watch(&dir, RecursiveMode::NonRecursive) {
            if dir == root {
                return Err(format!("Failed to watch directory {}: {e}", dir.display()));
            }
            overflowed = true;
            continue;
        }
        watched += 1;
        let Ok(entries) = std::fs::read_dir(&dir) else {
            continue;
        };
        for entry in entries.flatten() {
            let Ok(ft) = entry.file_type() else {
                continue;
            };
            if !ft.is_dir() || ft.is_symlink() {
                continue;
            }
            if let Some(name) = entry.file_name().to_str() {
                if SKIPPED_SEGMENTS.contains(&name) {
                    continue;
                }
            }
            stack.push(entry.path());
        }
    }
    Ok(overflowed)
}

#[cfg(not(target_os = "linux"))]
fn attach_watches(watcher: &mut RecommendedWatcher, root: &Path) -> Result<bool, String> {
    watcher
        .watch(root, RecursiveMode::Recursive)
        .map_err(|e| format!("Failed to watch directory {}: {e}", root.display()))?;
    Ok(false)
}

pub fn start_watch(req: &WatchStartRequest) -> Result<WatchStartResponse, String> {
    let raw = PathBuf::from(&req.root);
    let root = std::fs::canonicalize(&raw).unwrap_or(raw);
    if !root.is_dir() {
        return Err(format!("Watch root is not a directory: {}", req.root));
    }
    let pending = Arc::new(Mutex::new(PendingState {
        changed: BTreeSet::new(),
        overflowed: false,
    }));
    let pending_cb = Arc::clone(&pending);
    let root_cb = root.clone();

    let mut watcher = notify::recommended_watcher(move |res| {
        record_event(&root_cb, &pending_cb, res);
    })
    .map_err(|e| format!("Failed to create OS file watcher: {e}"))?;

    let initial_overflow = attach_watches(&mut watcher, &root)?;
    if initial_overflow {
        if let Ok(mut s) = pending.lock() {
            s.overflowed = true;
        }
    }

    let id = registry().next_id.fetch_add(1, Ordering::Relaxed);
    let mut evicted = Vec::new();
    {
        let mut reg = registry()
            .state
            .lock()
            .map_err(|_| "Watch registry lock poisoned".to_string())?;
        while reg.watchers.len() >= MAX_ACTIVE_WATCHERS {
            let Some(oldest) = reg.order.pop_front() else {
                break;
            };
            if let Some(old_entry) = reg.watchers.remove(&oldest) {
                evicted.push(old_entry);
            }
        }
        reg.watchers.insert(
            id,
            WatchEntry {
                _watcher: watcher,
                pending,
            },
        );
        reg.order.push_back(id);
    }
    // Drop evicted OS watchers outside the global registry lock.
    drop(evicted);
    Ok(WatchStartResponse { handle_id: id })
}

pub fn drain_watch(req: &WatchHandleRequest) -> WatchDrainResponse {
    let pending = {
        let Ok(reg) = registry().state.lock() else {
            return WatchDrainResponse {
                active: false,
                overflowed: true,
                changed_paths: Vec::new(),
            };
        };
        let Some(entry) = reg.watchers.get(&req.handle_id) else {
            return WatchDrainResponse {
                active: false,
                overflowed: false,
                changed_paths: Vec::new(),
            };
        };
        Arc::clone(&entry.pending)
    };
    let Ok(mut state) = pending.lock() else {
        return WatchDrainResponse {
            active: true,
            overflowed: true,
            changed_paths: Vec::new(),
        };
    };
    let overflowed = state.overflowed;
    state.overflowed = false;
    let changed_paths: Vec<String> = state.changed.iter().cloned().collect();
    state.changed.clear();
    WatchDrainResponse {
        active: true,
        overflowed,
        changed_paths,
    }
}

pub fn stop_watch(req: &WatchHandleRequest) -> WatchStopResponse {
    let removed = registry()
        .state
        .lock()
        .ok()
        .and_then(|mut reg| {
            reg.order.retain(|&id| id != req.handle_id);
            reg.watchers.remove(&req.handle_id)
        });
    let stopped = removed.is_some();
    // Drop OS watcher outside the global registry lock.
    drop(removed);
    WatchStopResponse { stopped }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::thread;
    use std::time::Duration;

    #[test]
    fn watches_file_creation_and_drains() {
        let dir = std::env::temp_dir().join(format!("pilot-watch-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let started = start_watch(&WatchStartRequest {
            root: dir.to_string_lossy().to_string(),
        })
        .unwrap();

        thread::sleep(Duration::from_millis(120));
        fs::write(dir.join("hello.txt"), "world").unwrap();

        let mut saw_file = false;
        for _ in 0..20 {
            thread::sleep(Duration::from_millis(80));
            let drained = drain_watch(&WatchHandleRequest {
                handle_id: started.handle_id,
            });
            assert!(drained.active);
            if drained.changed_paths.iter().any(|p| p == "hello.txt") || drained.overflowed {
                saw_file = true;
                break;
            }
        }
        assert!(saw_file, "expected watcher to observe hello.txt");
        assert!(stop_watch(&WatchHandleRequest {
            handle_id: started.handle_id
        })
        .stopped);
        // Second stop is idempotent and draining stopped handle reports active=false
        assert!(!stop_watch(&WatchHandleRequest {
            handle_id: started.handle_id
        })
        .stopped);
        assert!(!drain_watch(&WatchHandleRequest {
            handle_id: started.handle_id
        })
        .active);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn filters_skipped_segments_handles_verbatim_prefix_and_caps_pending_overflow() {
        assert_eq!(
            strip_verbatim_prefix(Path::new(r"\\?\C:\repo\src")),
            PathBuf::from(r"C:\repo\src")
        );
        assert_eq!(
            strip_verbatim_prefix(Path::new(r"\\?\UNC\server\share\file")),
            PathBuf::from(r"\\server\share\file")
        );

        let root = PathBuf::from("/tmp/pilot-watch-unit");
        let pending = Mutex::new(PendingState {
            changed: BTreeSet::new(),
            overflowed: false,
        });
        let mut ev = Event::new(notify::EventKind::Modify(notify::event::ModifyKind::Data(
            notify::event::DataChange::Content,
        )));
        ev.paths.push(root.join(".git/index"));
        ev.paths.push(root.join("node_modules/pkg/a.js"));
        ev.paths.push(root.join("src/main.rs"));
        record_event(&root, &pending, Ok(ev));
        {
            let state = pending.lock().unwrap();
            assert!(!state.overflowed);
            assert_eq!(state.changed.len(), 1);
            assert!(state.changed.contains("src/main.rs"));
        }

        // Filling beyond MAX_PENDING_PATHS flips overflowed=true without unbounded growth
        let mut flood = Event::new(notify::EventKind::Create(notify::event::CreateKind::File));
        for i in 0..(MAX_PENDING_PATHS + 16) {
            flood.paths.push(root.join(format!("f_{i}.txt")));
        }
        record_event(&root, &pending, Ok(flood));
        let state = pending.lock().unwrap();
        assert!(state.overflowed);
        assert_eq!(state.changed.len(), MAX_PENDING_PATHS);
    }
}
