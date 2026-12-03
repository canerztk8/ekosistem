//! Eşleşmiş cihazların kal deposu (peers.json).

use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::fs;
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
        }
    }
}

pub struct PeerStore {
    path: PathBuf,
    peers: RwLock<Vec<Peer>>,
}

impl PeerStore {
    pub fn load(dir: &Path) -> Result<Self> {
        let path = dir.join("peers.json");
        let peers = match fs::read_to_string(&path) {
            Ok(text) => serde_json::from_str::<PeerFile>(&text)?.peers,
            Err(_) => Vec::new(),
        };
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
            .find(|p| p.secret == secret)
            .cloned()
    }

    /// Ekler; aynı kimlikli kayıt varsa yenisiyle değiştirir.
    pub fn add(&self, peer: Peer) -> Result<()> {
        let mut guard = self.peers.write().unwrap();
        guard.retain(|p| p.id != peer.id);
        guard.push(peer);
        self.save(&guard)
    }

    pub fn remove(&self, id: &str) -> Result<()> {
        let mut guard = self.peers.write().unwrap();
        guard.retain(|p| p.id != id);
        self.save(&guard)
    }

    fn save(&self, peers: &[Peer]) -> Result<()> {
        let file = PeerFile {
            peers: peers.to_vec(),
        };
        fs::write(&self.path, serde_json::to_string_pretty(&file)?)?;
        Ok(())
    }
}
