//! Kullanıcı ayarları (settings.json).

use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::RwLock;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SettingsData {
    /// Görünen cihaz adı; boşsa varsayılan ad kullanılır.
    #[serde(default)]
    pub device_name: Option<String>,
    /// İndirilen dosyaların klasörü.
    pub download_dir: String,
    /// Oturum açılışında başla.
    pub autostart: bool,
    /// Eşleşmiş cihazlardan gelen aktarımlar için de kullanıcıya sor.
    pub ask_before_accept: bool,
    /// Elle eklenen cihaz adresleri (`ip` ya da `ip:port`); keşif çalışmazsa yedek.
    pub static_addresses: Vec<String>,
    /// Arayüz dili (`en` varsayılan, `tr` Türkçe).
    pub language: String,
    /// Dosya Gezgini sağ tık menüsüne "Ekosistem ile gönder" ve "Gönder" (Send To) kısayolu
    /// eklensin mi. Yalnızca Windows'ta geçerlidir.
    pub explorer_menu: bool,
}

impl SettingsData {
    pub fn with_default_download_dir(default_download_dir: &Path) -> Self {
        Self {
            download_dir: default_download_dir.to_string_lossy().to_string(),
            ..Self::default()
        }
    }
}

impl Default for SettingsData {
    fn default() -> Self {
        Self {
            device_name: None,
            download_dir: String::new(),
            autostart: true,
            // Eşleşmiş cihazlar da olsa gelen her aktarım varsayılan olarak sorulur: tek seferlik
            // eşleşme verilmiş bir cihazın sessizce dosya bırakması ya da panoyu değiştirmesin.
            ask_before_accept: true,
            static_addresses: Vec::new(),
            language: "en".to_string(),
            explorer_menu: true,
        }
    }
}

impl SettingsData {
    /// Kayıtlı dil geçersizse varsayılana döner.
    pub fn language(&self) -> &'static str {
        if self.language == "tr" {
            "tr"
        } else {
            "en"
        }
    }
}

pub struct Settings {
    path: PathBuf,
    data: RwLock<SettingsData>,
}

impl Settings {
    pub fn load(dir: &Path, default_download_dir: &Path) -> Result<Self> {
        let defaults = SettingsData::with_default_download_dir(default_download_dir);
        let path = dir.join("settings.json");
        let data = crate::util::read_json_or_quarantine::<SettingsData>(&path).unwrap_or(defaults);
        Ok(Self {
            path,
            data: RwLock::new(data),
        })
    }

    pub fn get(&self) -> SettingsData {
        self.data.read().unwrap().clone()
    }

    pub fn update<F: FnOnce(&mut SettingsData)>(&self, change: F) -> Result<SettingsData> {
        let mut guard = self.data.write().unwrap();
        change(&mut guard);
        let snapshot = guard.clone();
        drop(guard);
        crate::util::write_atomic(&self.path, &serde_json::to_vec_pretty(&snapshot)?)?;
        Ok(snapshot)
    }
}
