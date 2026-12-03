//! Pencere yönetimi: ana pencere ve sağ altta beliren bildirim bandı.
//! Pencere yokken WebView süreci hiç çalışmaz; bu yüzden pencereler isteğe bağlı açılır.

use serde_json::Value;
use std::sync::atomic::Ordering;
use tauri::{
    AppHandle, Emitter, Manager, PhysicalPosition, WebviewUrl, WebviewWindow, WebviewWindowBuilder,
};

use crate::AppState;

const BAND_W: f64 = 420.0;
const BAND_H: f64 = 190.0;

/// Ana pencereyi gösterir (yoksa oluşturur) ve istenen sekmeye geçer.
pub fn show_main(app: &AppHandle, tab: &str) {
    let handle = app.clone();
    let tab = tab.to_string();
    let result = app.run_on_main_thread(move || {
        let state = handle.state::<AppState>();
        state.announcing.store(true, Ordering::Relaxed);
        state.discovery().set_announce(true);
        match handle.get_webview_window("main") {
            Some(w) => {
                let _ = w.show();
                let _ = w.unminimize();
                let _ = w.set_focus();
                let tab_js = serde_json::to_string(&tab).unwrap_or_else(|_| "\"send\"".into());
                let _ = w.eval(&format!("window.ui && window.ui.showTab({tab_js})"));
            }
            None => {
                *state.pending_tab.lock().unwrap() = Some(tab);
                let built = WebviewWindowBuilder::new(
                    &handle,
                    "main",
                    WebviewUrl::App("index.html".into()),
                )
                .title("Ekosistem")
                .inner_size(900.0, 640.0)
                .min_inner_size(720.0, 500.0)
                .center()
                .build();
                if let Err(e) = built {
                    log::error!("ana pencere açılamadı: {e}");
                }
            }
        }
    });
    if let Err(e) = result {
        log::error!("ana pencere komutu gönderilemedi: {e}");
    }
}

/// Bandı gösterir ve içeriği gönderir. Sayfa henüz hazır değilse `band_ready` ile istenir.
pub fn show_band(app: &AppHandle, payload: Value) {
    *app.state::<AppState>().last_band.lock().unwrap() = Some(payload.clone());
    let handle = app.clone();
    let result = app.run_on_main_thread(move || {
        let window = match handle.get_webview_window("band") {
            Some(w) => w,
            None => match WebviewWindowBuilder::new(
                &handle,
                "band",
                WebviewUrl::App("band.html".into()),
            )
            .title("Ekosistem")
            .decorations(false)
            .always_on_top(true)
            .resizable(false)
            .skip_taskbar(true)
            .visible(false)
            .focused(false)
            .shadow(true)
            .inner_size(BAND_W, BAND_H)
            .build()
            {
                Ok(w) => w,
                Err(e) => {
                    log::error!("band penceresi açılamadı: {e}");
                    return;
                }
            },
        };
        place_bottom_right(&window);
        let _ = window.show();
        let _ = window.emit("band", payload);
    });
    if let Err(e) = result {
        log::error!("band komutu gönderilemedi: {e}");
    }
}

/// Bandı görev çubuğunun hemen üstüne, ekranın sağ altına yerleştirir.
fn place_bottom_right(window: &WebviewWindow) {
    let Ok(Some(monitor)) = window.current_monitor() else {
        return;
    };
    let origin = monitor.position();
    let size = monitor.size();
    let scale = window.scale_factor().unwrap_or(1.0);
    let (width, height) = match window.outer_size() {
        Ok(s) => (s.width as i32, s.height as i32),
        Err(_) => ((BAND_W * scale) as i32, (BAND_H * scale) as i32),
    };
    let margin = (16.0 * scale) as i32;
    let taskbar = (56.0 * scale) as i32;
    let x = origin.x + size.width as i32 - width - margin;
    let y = origin.y + size.height as i32 - height - taskbar - margin;
    let _ = window.set_position(PhysicalPosition::new(x, y));
}
