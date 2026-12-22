//! Pencere yönetimi: ana pencere ve sağ altta beliren bildirim bandı.
//! Pencere yokken WebView süreci hiç çalışmaz; bu yüzden pencereler isteğe bağlı açılır.

use serde_json::Value;
use std::sync::atomic::Ordering;
use tauri::{
    AppHandle, Emitter, LogicalSize, Manager, PhysicalPosition, WebviewUrl, WebviewWindow,
    WebviewWindowBuilder, WindowEvent,
};

use crate::band::Next;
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
        state.monitor_wake.notify_one();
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

/// Bandı sıraya koyar; ekranda yanıt bekleyen bir soru yoksa hemen gösterir.
pub fn show_band(app: &AppHandle, payload: Value) {
    let shown = app.state::<AppState>().band.lock().unwrap().push(payload);
    if let Some(payload) = shown {
        present(app, payload);
    }
}

/// Kapanan bandın ardından yapılacak işi uygular.
pub fn next_band(app: &AppHandle, next: Next) {
    match next {
        Next::Show(payload) => present(app, payload),
        Next::Close => {
            let handle = app.clone();
            let _ = app.run_on_main_thread(move || {
                // Bu arada yeni bir band gelmiş olabilir.
                if handle.state::<AppState>().band.lock().unwrap().current().is_some() {
                    return;
                }
                if let Some(w) = handle.get_webview_window("band") {
                    let _ = w.destroy();
                }
            });
        }
        Next::Ignore => {}
    }
}

/// Kullanıcı band penceresini kapatırsa (Alt+F4) soru reddedilmiş sayılır. Pencere kapanırken
/// gelen band, pencere yok olduktan sonra yeniden açılır.
pub fn on_band_event(app: &AppHandle, event: &WindowEvent) {
    let state = app.state::<AppState>();
    match event {
        WindowEvent::CloseRequested { .. } => {
            let next = {
                let mut band = state.band.lock().unwrap();
                let Some(current) = band.current().cloned() else {
                    return;
                };
                if let Some(id) = current["requestId"].as_str() {
                    state.pending_accepts.lock().unwrap().remove(id);
                }
                band.close(current["seq"].as_u64().unwrap_or_default())
            };
            // Sırada band varsa pencere yok olunca (aşağıda) yeniden açılır.
            drop(next);
        }
        WindowEvent::Destroyed => {
            let current = state.band.lock().unwrap().current().cloned();
            if let Some(payload) = current {
                present(app, payload);
            }
        }
        _ => {}
    }
}

/// Pencereyi (yoksa oluşturup) gösterir ve içeriği gönderir. Sayfa henüz hazır değilse içeriği
/// `band_ready` ile kendisi ister.
fn present(app: &AppHandle, payload: Value) {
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

/// Pencere yüksekliğini sayfanın ölçtüğü içerik yüksekliğine getirir.
pub fn fit_band(app: &AppHandle, height: f64) {
    if !height.is_finite() {
        return;
    }
    let handle = app.clone();
    let _ = app.run_on_main_thread(move || {
        if let Some(w) = handle.get_webview_window("band") {
            let _ = w.set_size(LogicalSize::new(BAND_W, height.clamp(80.0, 420.0)));
            place_bottom_right(&w);
        }
    });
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
