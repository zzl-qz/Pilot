use serde::{Deserialize, Serialize};
use std::time::{SystemTime, UNIX_EPOCH};

pub const ALERT_WINDOW_LABEL: &str = "pilot-floating-alert";
pub const ALERT_WIDTH: u32 = 384;
pub const ALERT_MIN_HEIGHT: u32 = 128;
pub const ALERT_MAX_HEIGHT: u32 = 540;
pub const ALERT_DEFAULT_HEIGHT: u32 = 220;
pub const DEFAULT_AUTO_CLOSE_MS: u64 = 7_000;
const ALERT_MARGIN: i32 = 16;
const MAX_ALERT_ITEMS: usize = 20;

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FloatingAlertInput {
    pub id: Option<String>,
    pub kind: Option<String>,
    pub session_id: Option<String>,
    pub session_title: Option<String>,
    pub call_id: Option<String>,
    pub title: Option<String>,
    pub body: Option<String>,
    pub category_label: Option<String>,
    pub high_risk: Option<bool>,
    pub options: Option<Vec<String>>,
    pub expires_at: Option<serde_json::Value>,
    pub theme: Option<String>,
    pub auto_close_ms: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FloatingAlertItem {
    pub id: String,
    pub kind: String,
    pub session_id: String,
    pub session_title: String,
    pub call_id: String,
    pub title: String,
    pub body: String,
    pub category_label: String,
    pub high_risk: bool,
    pub options: Vec<String>,
    pub expires_at: Option<u64>,
    pub theme: String,
    pub urgent: bool,
    pub auto_close_ms: u64,
    pub updated_at: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AlertActionPayload {
    pub action: String,
    #[serde(default)]
    pub id: Option<String>,
    #[serde(default)]
    pub session_id: Option<String>,
    #[serde(default)]
    pub call_id: Option<String>,
    #[serde(default)]
    pub choice: Option<String>,
    #[serde(default)]
    pub reason: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AlertStateSnapshot {
    pub items: Vec<FloatingAlertItem>,
    pub theme: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AlertBounds {
    pub x: i32,
    pub y: i32,
    pub width: u32,
    pub height: u32,
}

#[derive(Debug, Clone, Copy)]
pub struct WorkArea {
    pub x: i32,
    pub y: i32,
    pub width: u32,
    pub height: u32,
}

#[derive(Debug, Default)]
pub struct AlertQueue {
    items: Vec<FloatingAlertItem>,
    theme: String,
    height: u32,
}

impl AlertQueue {
    pub fn new() -> Self {
        Self {
            items: Vec::new(),
            theme: "dark".to_string(),
            height: ALERT_DEFAULT_HEIGHT,
        }
    }

    pub fn set_theme(&mut self, theme: &str) {
        if theme == "light" || theme == "dark" {
            self.theme = theme.to_string();
        }
    }

    pub fn theme(&self) -> &str {
        if self.theme == "light" {
            "light"
        } else {
            "dark"
        }
    }

    pub fn set_height(&mut self, raw: u32) -> u32 {
        self.height = raw.clamp(ALERT_MIN_HEIGHT, ALERT_MAX_HEIGHT);
        self.height
    }

    pub fn height(&self) -> u32 {
        self.height.clamp(ALERT_MIN_HEIGHT, ALERT_MAX_HEIGHT)
    }

    pub fn upsert(&mut self, item: FloatingAlertItem) -> (String, usize) {
        if let Some(pos) = self.items.iter().position(|existing| existing.id == item.id) {
            self.items.remove(pos);
        }
        let id = item.id.clone();
        if item.theme == "light" || item.theme == "dark" {
            self.theme = item.theme.clone();
        }
        self.items.insert(0, item);
        // Urgent items (approval / question) stay ahead of passive notices (done / error).
        self.items
            .sort_by(|a, b| b.urgent.cmp(&a.urgent).then(b.updated_at.cmp(&a.updated_at)));
        self.items.truncate(MAX_ALERT_ITEMS);
        (id, self.items.len())
    }

    pub fn dismiss(&mut self, id: &str) -> usize {
        self.items.retain(|item| item.id != id);
        self.items.len()
    }

    pub fn clear(&mut self) {
        self.items.clear();
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn snapshot(&self) -> AlertStateSnapshot {
        AlertStateSnapshot {
            items: self.items.clone(),
            theme: self.theme().to_string(),
        }
    }
}

fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn clean_text(raw: Option<&str>, max_chars: usize) -> String {
    let trimmed = raw.unwrap_or("").trim();
    let count = trimmed.chars().count();
    if count <= max_chars {
        trimmed.to_string()
    } else if max_chars > 1 {
        let mut s: String = trimmed.chars().take(max_chars - 1).collect();
        s.push('…');
        s
    } else {
        trimmed.chars().take(max_chars).collect()
    }
}

pub fn normalize_alert_payload(input: &FloatingAlertInput) -> Option<FloatingAlertItem> {
    let kind = match input.kind.as_deref() {
        Some("approval") => "approval",
        Some("question") => "question",
        Some("error") => "error",
        _ => "done",
    };
    let call_id = clean_text(input.call_id.as_deref(), 160);
    let raw_id = clean_text(input.id.as_deref(), 160);
    let title = clean_text(input.title.as_deref(), 160);
    if title.is_empty() && raw_id.is_empty() && call_id.is_empty() {
        return None;
    }
    let id = if !raw_id.is_empty() {
        raw_id
    } else if !call_id.is_empty() {
        call_id.clone()
    } else {
        format!("alert-{}", now_millis())
    };

    let options = input
        .options
        .as_deref()
        .unwrap_or(&[])
        .iter()
        .map(|s| clean_text(Some(s.as_str()), 240))
        .filter(|s| !s.is_empty())
        .take(8)
        .collect::<Vec<_>>();

    let expires_at = match &input.expires_at {
        Some(serde_json::Value::Number(n)) => n.as_u64().filter(|&v| v > 0),
        _ => None,
    };

    let urgent = kind == "approval" || kind == "question";
    let auto_close_ms = if urgent {
        0
    } else {
        input.auto_close_ms.unwrap_or(DEFAULT_AUTO_CLOSE_MS)
    };
    let theme = match input.theme.as_deref() {
        Some("light") => "light",
        _ => "dark",
    };

    Some(FloatingAlertItem {
        id,
        kind: kind.to_string(),
        session_id: clean_text(input.session_id.as_deref(), 160),
        session_title: clean_text(input.session_title.as_deref(), 120),
        call_id,
        title,
        body: clean_text(input.body.as_deref(), 1200),
        category_label: clean_text(input.category_label.as_deref(), 48),
        high_risk: input.high_risk.unwrap_or(false),
        options,
        expires_at,
        theme: theme.to_string(),
        urgent,
        auto_close_ms,
        updated_at: now_millis(),
    })
}

/// Computes floating alert coordinates from the primary screen work area:
/// top-right on macOS, bottom-right on Windows & Linux, clamped inside bounds.
pub fn compute_alert_bounds(area: WorkArea, height: u32, macos_top_right: bool) -> AlertBounds {
    let max_w = area.width.saturating_sub((ALERT_MARGIN * 2) as u32).max(240);
    let max_h = area
        .height
        .saturating_sub((ALERT_MARGIN * 2) as u32)
        .max(ALERT_MIN_HEIGHT);
    let w = ALERT_WIDTH.clamp(240, max_w);
    let h = height.clamp(ALERT_MIN_HEIGHT, ALERT_MAX_HEIGHT.min(max_h));

    let max_x = area.x + area.width as i32 - w as i32;
    let x = (area.x + area.width as i32 - w as i32 - ALERT_MARGIN).clamp(area.x, max_x.max(area.x));

    let max_y = area.y + area.height as i32 - h as i32;
    let raw_y = if macos_top_right {
        area.y + ALERT_MARGIN
    } else {
        area.y + area.height as i32 - h as i32 - ALERT_MARGIN
    };
    let y = raw_y.clamp(area.y, max_y.max(area.y));

    AlertBounds {
        x,
        y,
        width: w,
        height: h,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn computes_top_right_on_macos_and_bottom_right_on_win_linux() {
        let area = WorkArea {
            x: 0,
            y: 25,
            width: 1440,
            height: 875,
        };
        let mac = compute_alert_bounds(area, 220, true);
        assert_eq!(mac.width, ALERT_WIDTH);
        assert_eq!(mac.height, 220);
        assert_eq!(mac.x, 1440 - 384 - 16);
        assert_eq!(mac.y, 25 + 16);

        let win = compute_alert_bounds(area, 220, false);
        assert_eq!(win.x, 1440 - 384 - 16);
        assert_eq!(win.y, 25 + 875 - 220 - 16);
    }

    #[test]
    fn alert_queue_prioritizes_urgent_and_deduplicates_by_id() {
        let mut q = AlertQueue::new();
        let done = normalize_alert_payload(&FloatingAlertInput {
            id: Some("done-1".into()),
            kind: Some("done".into()),
            session_id: Some("s1".into()),
            session_title: Some("Task A".into()),
            call_id: None,
            title: Some("完成".into()),
            body: Some("ok".into()),
            category_label: None,
            high_risk: None,
            options: None,
            expires_at: None,
            theme: Some("dark".into()),
            auto_close_ms: Some(5000),
        })
        .unwrap();
        let approval = normalize_alert_payload(&FloatingAlertInput {
            id: Some("app-1".into()),
            kind: Some("approval".into()),
            session_id: Some("s2".into()),
            session_title: Some("Task B".into()),
            call_id: Some("c1".into()),
            title: Some("等待批准".into()),
            body: Some("rm -rf".into()),
            category_label: None,
            high_risk: Some(true),
            options: None,
            expires_at: None,
            theme: Some("light".into()),
            auto_close_ms: None,
        })
        .unwrap();

        q.upsert(done);
        q.upsert(approval);
        let snap = q.snapshot();
        assert_eq!(snap.items.len(), 2);
        assert_eq!(snap.items[0].id, "app-1");
        assert!(snap.items[0].urgent);
        assert_eq!(snap.items[0].auto_close_ms, 0);
        assert_eq!(snap.theme, "light");

        assert_eq!(q.dismiss("app-1"), 1);
        assert_eq!(q.dismiss("done-1"), 0);
        assert!(q.is_empty());
    }
}
