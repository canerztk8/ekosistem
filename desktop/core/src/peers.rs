//! Eşleşmiş cihazların kal deposu (peers.json).

use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::RwLock;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Peer {
    pub id: String,
    pub name: String,
    pub platform: String,
    /// Karşı cihazın sertifika parmak izi; istemci buna sabitlenir.
    pub fingerprint: String,
    /// İki yön için ortak sır (Bearer).
    pub secret: String,
    pub paired_at: u64,
    /// Kullanıcının bu cihaza verdiği ad; boşsa cihazın kendi adı gösterilir.
    #[serde(default)]
    pub alias: Option<String>,
}

#[derive(Default, Serialize, Deserialize)]
struct PeerFile {
    peers: Vec<Peer>,
}

impl Peer {
    /// Kimliği henüz bilinmeyen bağlantılar için boş kayıt.
    pub fn empty() -> Self {
        Self {
            id: String::new(),
            name: String::new(),
            platform: String::new(),
            fingerprint: String::new(),
            secret: String::new(),
            paired_at: 0,
            alias: None,
        }
    }

    /// Arayüzde gösterilecek ad: varsa takma ad, yoksa cihazın bildirdiği ad.
    pub fn display_name(&self) -> &str {
        self.alias
            .as_deref()
            .map(str::trim)
            .filter(|a| !a.is_empty())
            .unwrap_or(&self.name)
    }
}

pub struct PeerStore {
    path: PathBuf,
    peers: RwLock<Vec<Peer>>,
}

impl PeerStore {
    pub fn load(dir: &Path) -> Result<Self> {
        let path = dir.join("peers.json");
        // Bozuk dosya kenara alınır ve boş listeyle devam edilir; uygulama açılmaz hâle gelmez.
        let peers = crate::util::read_json_or_quarantine::<PeerFile>(&path)
            .map(|f| f.peers)
            .unwrap_or_default();
        Ok(Self {
            path,
            peers: RwLock::new(peers),
        })
    }

    pub fn list(&self) -> Vec<Peer> {
        self.peers.read().unwrap().clone()
    }

    pub fn get(&self, id: &str) -> Option<Peer> {
        self.peers
            .read()
            .unwrap()
            .iter()
            .find(|p| p.id == id)
            .cloned()
    }

    pub fn by_secret(&self, secret: &str) -> Option<Peer> {
        self.peers
            .read()
            .unwrap()
            .iter()
            .find(|p| crate::util::secret_equals(&p.secret, secret))
            .cloned()
    }

    /// Ekler; aynı kimlikli kayıt varsa yenisiyle değiştirir. Yeniden eşleşmede kullanıcının
    /// verdiği takma ad korunur.
    pub fn add(&self, mut peer: Peer) -> Result<()> {
        let mut guard = self.peers.write().unwrap();
        if peer.alias.is_none() {
            peer.alias = guard
                .iter()
                .find(|p| p.id == peer.id)
                .and_then(|p| p.alias.clone());
        }
        guard.retain(|p| p.id != peer.id);
        guard.push(peer);
        self.save(&guard)
    }

    pub fn remove(&self, id: &str) -> Result<()> {
        let mut guard = self.peers.write().unwrap();
        guard.retain(|p| p.id != id);
        self.save(&guard)
    }

    /// Cihaza kullanıcı adı verir; boş ad takma adı kaldırır.
    pub fn rename(&self, id: &str, alias: &str) -> Result<()> {
        let alias = alias.trim();
        if alias.chars().count() > 32 {
            anyhow::bail!("name must be at most 32 characters");
        }
        let mut guard = self.peers.write().unwrap();
        let Some(peer) = guard.iter_mut().find(|p| p.id == id) else {
            anyhow::bail!("device is not paired");
        };
        peer.alias = (!alias.is_empty()).then(|| alias.to_string());
        self.save(&guard)
    }

    fn save(&self, peers: &[Peer]) -> Result<()> {
        let file = PeerFile {
            peers: peers.to_vec(),
        };
        crate::util::write_atomic(&self.path, &serde_json::to_vec_pretty(&file)?).map_err(Into::into)
    }
}
