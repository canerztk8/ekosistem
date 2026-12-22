//! Bulunan cihazların tablosu ve bir cihaza ulaşılabilen adresin aranması.
//!
//! Keşif iki kaynaktan gelir: UDP duyurusu (iki saniyede bir tekrarlanır) ve mDNS (kayıt
//! değişmedikçe tekrar bildirilmez). Bu yüzden "çevrimiçi" yalnızca son görülme zamanına
//! bakılarak belirlenemez: mDNS kaydı duran cihaz da çevrimiçidir.

use crate::client::{pairing_lost, Client, PairingLost};
use crate::discovery::Device;
use crate::Peer;
use futures_util::stream::{FuturesUnordered, StreamExt};
use std::collections::HashMap;
use std::net::IpAddr;
use std::time::{Duration, Instant};

/// Duyuru yapan cihaz bu süre boyunca çevrimiçi sayılır.
pub const ONLINE_WINDOW: Duration = Duration::from_secs(90);
/// Bir cihaz için hatırlanan en fazla adres.
const MAX_ENDPOINTS: usize = 8;
/// Adres başına yoklama süresi.
const PROBE_TIMEOUT: Duration = Duration::from_millis(3000);

pub type Endpoint = (IpAddr, u16);

#[derive(Clone, Debug)]
pub struct DeviceEntry {
    pub id: String,
    pub name: String,
    pub platform: String,
    /// Bilinen adresler; en son görülen başta.
    pub endpoints: Vec<Endpoint>,
    /// mDNS kaydı duruyor ve cihaz son yoklamada yanıtsız kalmadı.
    pub via_mdns: bool,
    last_seen: Instant,
}

impl DeviceEntry {
    pub fn is_online(&self) -> bool {
        self.via_mdns || self.last_seen.elapsed() < ONLINE_WINDOW
    }

    /// Arayüzde gösterilecek adres.
    pub fn preferred(&self) -> Option<Endpoint> {
        self.endpoints.iter().min_by_key(|(ip, _)| addr_rank(ip)).copied()
    }

    fn remember(&mut self, seen: impl IntoIterator<Item = Endpoint>) {
        let mut fresh: Vec<Endpoint> = Vec::new();
        for e in seen.into_iter().chain(self.endpoints.iter().copied()) {
            if !fresh.contains(&e) {
                fresh.push(e);
            }
        }
        fresh.truncate(MAX_ENDPOINTS);
        self.endpoints = fresh;
    }
}

/// Bağlantı için adreslerin tercih sırası: ev ağı (özel IPv4), diğer IPv4, sanal ağ (100.64/10,
/// Tailscale gibi), genel IPv6; kendine atanmış 169.254 ve bölge kimliği isteyen `fe80::` en son.
pub fn addr_rank(a: &IpAddr) -> u8 {
    match a {
        IpAddr::V4(v4) if v4.is_loopback() => 6,
        IpAddr::V4(v4) if v4.is_link_local() => 4,
        IpAddr::V4(v4) if v4.is_private() => 0,
        IpAddr::V4(v4) if v4.octets()[0] == 100 && (64..128).contains(&v4.octets()[1]) => 2,
        IpAddr::V4(_) => 1,
        IpAddr::V6(v6) if v6.is_loopback() => 6,
        IpAddr::V6(v6) if v6.is_unicast_link_local() => 5,
        IpAddr::V6(_) => 3,
    }
}

#[derive(Default)]
pub struct DeviceTable {
    devices: HashMap<String, DeviceEntry>,
}

impl DeviceTable {
    /// Cihaz görüldü. Dönen değer, arayüzde bir şeyin değişip değişmediğidir.
    pub fn seen(&mut self, device: &Device) -> bool {
        let endpoints: Vec<Endpoint> = device.addrs.iter().map(|a| (*a, device.port)).collect();
        match self.devices.get_mut(&device.id) {
            Some(e) => {
                let before = (e.is_online(), e.name.clone(), e.platform.clone(), e.preferred());
                e.name = device.name.clone();
                e.platform = device.platform.clone();
                e.via_mdns |= device.via_mdns;
                e.last_seen = Instant::now();
                e.remember(endpoints);
                before != (true, e.name.clone(), e.platform.clone(), e.preferred())
            }
            None => {
                let mut e = DeviceEntry {
                    id: device.id.clone(),
                    name: device.name.clone(),
                    platform: device.platform.clone(),
                    endpoints: Vec::new(),
                    via_mdns: device.via_mdns,
                    last_seen: Instant::now(),
                };
                e.remember(endpoints);
                self.devices.insert(device.id.clone(), e);
                true
            }
        }
    }

    /// Cihaz bu adresten yanıt verdi. Tabloda olmayan (yalnız elle eklenmiş) cihaz için kayıt açılır.
    pub fn reached(&mut self, peer: &Peer, at: Endpoint) -> bool {
        self.seen(&Device {
            id: peer.id.clone(),
            name: self
                .devices
                .get(&peer.id)
                .map(|e| e.name.clone())
                .unwrap_or_else(|| peer.name.clone()),
            platform: peer.platform.clone(),
            addrs: vec![at.0],
            port: at.1,
            via_mdns: false,
        })
    }

    /// Hiçbir adresten yanıt gelmedi: adresler hatırlanır, cihaz çevrimdışı görünür.
    pub fn unreachable(&mut self, id: &str) -> bool {
        let Some(e) = self.devices.get_mut(id) else {
            return false;
        };
        let was = e.is_online();
        e.via_mdns = false;
        if let Some(past) = Instant::now().checked_sub(ONLINE_WINDOW) {
            e.last_seen = past;
        }
        was
    }

    /// mDNS kaydı geri çekildi (uygulama kapandı). Adresler kalır; UDP duyurusu sürüyorsa
    /// cihaz yine çevrimiçi sayılır.
    pub fn lost(&mut self, id: &str) -> bool {
        let Some(e) = self.devices.get_mut(id) else {
            return false;
        };
        let was = e.is_online();
        e.via_mdns = false;
        was != e.is_online()
    }

    pub fn get(&self, id: &str) -> Option<&DeviceEntry> {
        self.devices.get(id)
    }

    pub fn online(&self) -> impl Iterator<Item = &DeviceEntry> {
        self.devices.values().filter(|e| e.is_online())
    }

    /// Cihazın bağlanma adayları: bilinen adresler, sonra elle eklenenler.
    pub fn candidates(&self, id: &str, statics: &[Endpoint]) -> Vec<Endpoint> {
        let mut out = self
            .devices
            .get(id)
            .map(|e| e.endpoints.clone())
            .unwrap_or_default();
        out.sort_by_key(|(ip, _)| addr_rank(ip));
        for s in statics {
            if !out.contains(s) {
                out.push(*s);
            }
        }
        out
    }
}

/// Eşleşmiş bir cihazın aranmasının sonucu.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Located {
    Ready(Endpoint),
    /// Cihaz yanıt verdi ama eşleşmeyi tanımıyor.
    PairingLost(PairingLost),
    NotFound,
}

/// Adayların hepsini aynı anda yoklar; eşleşmeyi tanıyan ilk adresi döndürür. Adaylardan biri
/// başka bir cihaza ait olabileceğinden (adresler değişir) kimlik de denetlenir.
pub async fn locate_paired(peer: &Peer, my_id: &str, candidates: &[Endpoint]) -> Located {
    let mut probes: FuturesUnordered<_> = candidates
        .iter()
        .map(|at| probe_paired(peer, my_id, *at))
        .collect();
    let mut result = Located::NotFound;
    while let Some(found) = probes.next().await {
        match found {
            Located::Ready(_) => return found,
            Located::PairingLost(_) => result = found,
            Located::NotFound => {}
        }
    }
    result
}

async fn probe_paired(peer: &Peer, my_id: &str, at: Endpoint) -> Located {
    let Ok(client) = Client::pinned(peer, at.0, at.1) else {
        return Located::NotFound;
    };
    match tokio::time::timeout(PROBE_TIMEOUT, client.info(my_id)).await {
        Ok(Ok(info)) if info.id == peer.id => {}
        Ok(Err(e)) if pairing_lost(&e) == Some(PairingLost::CertificateChanged) => {
            // Adres artık başka bir cihazın olabilir; yalnız aynı kimlik "yenilenmiş" sayılır.
            return match locate(&peer.id, my_id, &[at]).await {
                Some(_) => Located::PairingLost(PairingLost::CertificateChanged),
                None => Located::NotFound,
            };
        }
        _ => return Located::NotFound,
    }
    // `info` herkese açıktır; sırrın hâlâ geçerli olduğunu yalnız yetkili istek gösterir.
    match tokio::time::timeout(PROBE_TIMEOUT, client.health()).await {
        Ok(Err(e)) => match pairing_lost(&e) {
            Some(lost) => Located::PairingLost(lost),
            None => Located::Ready(at),
        },
        Ok(Ok(())) => Located::Ready(at),
        Err(_) => Located::NotFound,
    }
}

/// Eşleşme adımı için: sertifika henüz bilinmediğinden yalnız kimlik denetlenir.
pub async fn locate(device_id: &str, my_id: &str, candidates: &[Endpoint]) -> Option<Endpoint> {
    let mut probes: FuturesUnordered<_> = candidates
        .iter()
        .map(|at| async move {
            let client = Client::unpinned(at.0, at.1).ok()?;
            let info = tokio::time::timeout(PROBE_TIMEOUT, client.info(my_id))
                .await
                .ok()?
                .ok()?;
            (info.id == device_id).then_some(*at)
        })
        .collect();
    while let Some(found) = probes.next().await {
        if found.is_some() {
            return found;
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn device(addrs: &[&str], port: u16, via_mdns: bool) -> Device {
        Device {
            id: "p".into(),
            name: "Telefon".into(),
            platform: "android".into(),
            addrs: addrs.iter().map(|a| a.parse().unwrap()).collect(),
            port,
            via_mdns,
        }
    }

    fn age(table: &mut DeviceTable, by: Duration) {
        let e = table.devices.get_mut("p").unwrap();
        e.last_seen = Instant::now().checked_sub(by).unwrap();
    }

    #[test]
    fn mdns_device_stays_online_without_repeated_events() {
        let mut t = DeviceTable::default();
        assert!(t.seen(&device(&["192.168.1.5"], 43110, true)));
        age(&mut t, ONLINE_WINDOW * 2);
        assert!(t.get("p").unwrap().is_online(), "mDNS kaydı dururken çevrimiçi");
        assert!(t.lost("p"));
        assert!(!t.get("p").unwrap().is_online());
        assert_eq!(t.candidates("p", &[]).len(), 1, "adres hatırlanmalı");
    }

    #[test]
    fn udp_sighting_does_not_hide_the_mdns_record() {
        let mut t = DeviceTable::default();
        t.seen(&device(&["192.168.1.5"], 43110, true));
        t.seen(&device(&["192.168.1.5"], 43110, false));
        age(&mut t, ONLINE_WINDOW * 2);
        assert!(t.get("p").unwrap().is_online());
    }

    #[test]
    fn addresses_are_merged_and_ranked() {
        let mut t = DeviceTable::default();
        t.seen(&device(&["169.254.3.4", "100.80.1.1", "fe80::1"], 43110, true));
        t.seen(&device(&["192.168.1.5"], 43111, false));
        let home: Endpoint = ("192.168.1.5".parse().unwrap(), 43111);
        let manual: Endpoint = ("10.0.0.9".parse().unwrap(), 43110);
        let c = t.candidates("p", &[manual, home]);
        assert_eq!(c[0], home);
        assert_eq!(c.last(), Some(&manual));
        assert_eq!(c.len(), 5, "tekrar eden adres bir kez denenir");
        assert_eq!(t.get("p").unwrap().preferred(), Some(home));
    }

    #[test]
    fn unreachable_device_returns_when_seen_again() {
        let mut t = DeviceTable::default();
        t.seen(&device(&["192.168.1.5"], 43110, true));
        assert!(t.unreachable("p"));
        assert!(!t.get("p").unwrap().is_online());
        assert!(!t.unreachable("p"), "ikinci kez değişiklik sayılmaz");
        assert!(t.seen(&device(&["192.168.1.5"], 43110, false)));
        assert!(t.get("p").unwrap().is_online());
    }
}
