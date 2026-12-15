use notify::{Event, EventKind, RecommendedWatcher, RecursiveMode, Watcher};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeSet, HashMap};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

const MAX_PENDING_PATHS: usize = 4096;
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
    watchers: Mutex<HashMap<u64, WatchEntry>>,
}

fn registry() -> &'static WatchRegistry {
    static REGISTRY: OnceLock<WatchRegistry> = OnceLock::new();
    REGISTRY.get_or_init(|| WatchRegistry {
        next_id: AtomicU64::new(1),
        watchers: Mutex::new(HashMap::new()),
    })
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
                let rel = match path.strip_prefix(root) {
                    Ok(r) => r,
                    Err(_) => continue,
                };
                if rel.as_os_str().is_empty() || is_skipped_rel(rel) {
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

    watcher
        .watch(&root, RecursiveMode::Recursive)
        .map_err(|e| format!("Failed to watch directory {}: {e}", root.display()))?;

    let id = registry().next_id.fetch_add(1, Ordering::Relaxed);
    let mut map = registry()
        .watchers
        .lock()
        .map_err(|_| "Watch registry lock poisoned".to_string())?;
    map.insert(
        id,
        WatchEntry {
            _watcher: watcher,
            pending,
        },
    );
    Ok(WatchStartResponse { handle_id: id })
}

pub fn drain_watch(req: &WatchHandleRequest) -> WatchDrainResponse {
    let Ok(map) = registry().watchers.lock() else {
        return WatchDrainResponse {
            active: false,
            overflowed: true,
            changed_paths: Vec::new(),
        };
    };
    let Some(entry) = map.get(&req.handle_id) else {
        return WatchDrainResponse {
            active: false,
            overflowed: false,
            changed_paths: Vec::new(),
        };
    };
    let Ok(mut state) = entry.pending.lock() else {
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
    let stopped = registry()
        .watchers
        .lock()
        .ok()
        .and_then(|mut map| map.remove(&req.handle_id))
        .is_some();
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
        let _ = fs::remove_dir_all(&dir);
    }
}
