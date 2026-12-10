//! Full-resolution posters for the Android app.
//!
//! The Android terminal can only show half-block "pixels", so posters look blurry.
//! Each drawn poster is recorded here and listed in a manifest file; the Android
//! activity paints the real image over those cells. Enabled by MOVIEBOX_NATIVE_POSTERS.

use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use image::DynamicImage;
use ratatui::{Frame, buffer::Buffer, buffer::Cell, layout::Rect};

struct Slot {
    rect: Rect,
    cells: Vec<Cell>,
    image: Arc<DynamicImage>,
}

#[derive(Default)]
struct State {
    slots: Vec<Slot>,
    saved: HashSet<PathBuf>,
    last: Option<String>,
}

static STATE: Mutex<Option<State>> = Mutex::new(None);

fn dir() -> Option<PathBuf> {
    std::env::var_os("MOVIEBOX_NATIVE_POSTERS").map(PathBuf::from)
}

/// Call right after a half-block poster was rendered into `area`.
pub fn record(frame: &mut Frame, area: Rect, image: &Arc<DynamicImage>) {
    if dir().is_none() {
        return;
    }
    let buf = frame.buffer_mut();
    let area = area.intersection(buf.area);
    // Shrink to the cells the picture really covers (it keeps its aspect ratio).
    let (mut x0, mut y0, mut x1, mut y1) = (u16::MAX, u16::MAX, 0, 0);
    for y in area.top()..area.bottom() {
        for x in area.left()..area.right() {
            if matches!(buf[(x, y)].symbol(), "\u{2580}" | "\u{2584}") {
                x0 = x0.min(x);
                y0 = y0.min(y);
                x1 = x1.max(x + 1);
                y1 = y1.max(y + 1);
            }
        }
    }
    if x0 >= x1 || y0 >= y1 {
        return;
    }
    let rect = Rect::new(x0, y0, x1 - x0, y1 - y0);
    let cells = snapshot(buf, rect);
    let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
    guard.get_or_insert_with(State::default).slots.push(Slot {
        rect,
        cells,
        image: Arc::clone(image),
    });
}

fn snapshot(buf: &Buffer, r: Rect) -> Vec<Cell> {
    r.positions().map(|p| buf[p].clone()).collect()
}

/// Call after every finished frame. Posters that a popup drew over are left out.
pub fn flush(buf: &Buffer) {
    let Some(dir) = dir() else { return };
    let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
    let state = guard.get_or_insert_with(State::default);
    let mut manifest = String::new();
    for slot in std::mem::take(&mut state.slots) {
        let r = slot.rect;
        if r.intersection(buf.area) != r || snapshot(buf, r) != slot.cells {
            continue;
        }
        // The Arc address plus the size identifies the decoded picture.
        let path = dir.join(format!(
            "{:x}_{}x{}.jpg",
            Arc::as_ptr(&slot.image) as usize,
            slot.image.width(),
            slot.image.height()
        ));
        if !state.saved.contains(&path) || !path.exists() {
            let _ = std::fs::create_dir_all(&dir);
            if slot.image.to_rgb8().save(&path).is_err() {
                continue;
            }
            state.saved.insert(path.clone());
        }
        manifest.push_str(&format!(
            "{}\t{}\t{}\t{}\t{}\n",
            r.x,
            r.y,
            r.width,
            r.height,
            path.display()
        ));
    }
    if state.last.as_deref() != Some(manifest.as_str()) {
        let tmp = dir.join("manifest.tmp");
        let _ = std::fs::create_dir_all(&dir);
        if std::fs::write(&tmp, &manifest).is_ok()
            && std::fs::rename(&tmp, dir.join("manifest.txt")).is_ok()
        {
            state.last = Some(manifest);
        }
    }
}
