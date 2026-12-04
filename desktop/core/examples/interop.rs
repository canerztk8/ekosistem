//! İki uygulamanın (Rust masaüstü ve Android) birbirine karşı sınanması için komut satırı aracı.
//!
//! ```text
//! cargo run -p ekosistem-core --example interop -- send-start <dir> <ip> <port>
//! cargo run -p ekosistem-core --example interop -- send <dir> <ip> <port> <pin> <file>
//! cargo run -p ekosistem-core --example interop -- recv <dir> <port> <download_dir> <seconds>
//! ```
//!
//! `send-start`: karşı taraftan eşleşme ister (karşı taraf PIN'i gösterir, bu araç PIN'i beklemez).
//! `send`: PIN ile eşleşmeyi başlatır, doğrulama kodunu otomatik onaylar ve dosyayı gönderir.
//! Kimlik `<dir>` içinde saklanır.
//! `recv`: masaüstü uygulamasının kullandığı sunucuyu ayağa kaldırır; PIN'i `<dir>/pin.txt`,
//! doğrulama kodunu `<dir>/code.txt` dosyasına yazar (kodu otomatik onaylar), alınan dosyaları
//! `<dir>/received.txt` dosyasına yazar.

use ekosistem_core::client::OutgoingFile;
use ekosistem_core::transfer::ReceivedFile;
use ekosistem_core::*;
use futures_util::future::BoxFuture;
use std::net::IpAddr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

struct FileHooks {
    dir: PathBuf,
    received: Mutex<Vec<(String, Vec<ReceivedFile>)>>,
}

impl UiHooks for FileHooks {
    fn on_pair_request(&self, _peer_name: &str, pin: &str) {
        let _ = std::fs::write(self.dir.join("pin.txt"), pin);
    }

    /// Bu araçta kullanıcı yoktur: kod dosyaya yazılır ve otomatik onaylanır. Yalnızca
    /// birlikte çalışabilirlik testi içindir; gerçek uygulamada kodu kullanıcı görür.
    fn confirm_pair<'a>(&'a self, peer_name: &'a str, code: &'a str) -> BoxFuture<'a, bool> {
        let _ = std::fs::write(self.dir.join("code.txt"), format!("{peer_name}\n{code}"));
        Box::pin(async move { true })
    }

    fn on_received(&self, peer_name: &str, files: &[ReceivedFile]) {
        let lines: Vec<String> = files
            .iter()
            .map(|f| format!("{}\t{}\t{}", f.name, f.size, f.sha256))
            .collect();
        let _ = std::fs::write(self.dir.join("received.txt"), format!("{peer_name}\n{}", lines.join("\n")));
        self.received.lock().unwrap().push((peer_name.to_string(), files.to_vec()));
    }
}

#[tokio::main(flavor = "multi_thread", worker_threads = 2)]
async fn main() -> anyhow::Result<()> {
    let args: Vec<String> = std::env::args().collect();
    let opt = |i: usize| args.get(i).cloned();
    match opt(1).as_deref() {
        Some("send-start") => {
            let dir = PathBuf::from(opt(2).unwrap());
            let ip: IpAddr = opt(3).unwrap().parse()?;
            let port: u16 = opt(4).unwrap().parse()?;
            let me = Identity::load_or_create(&dir, "Rust-Bilgisayar")?;
            Client::unpinned(ip, port)?.pair_start(&me).await?;
            println!("pair-start ok");
        }
        Some("send") => {
            let dir = PathBuf::from(opt(2).unwrap());
            let ip: IpAddr = opt(3).unwrap().parse()?;
            let port: u16 = opt(4).unwrap().parse()?;
            let pin = opt(5).unwrap();
            let file = PathBuf::from(opt(6).unwrap());
            let me = Identity::load_or_create(&dir, "Rust-Bilgisayar")?;
            let mut client = Client::unpinned(ip, port)?;
            let mut pairing = Pairing::generate()?;
            client.pair(&me, &pin, &mut pairing).await?;
            client.peer = client.confirm_pair(&me, pairing).await?;
            let summary = client.send_files(&[OutgoingFile::new(&file)], |_| {}).await?;
            println!("sent {} files, {} bytes", summary.files.len(), summary.total_bytes);
        }
        Some("recv") => {
            let dir = PathBuf::from(opt(2).unwrap());
            let port: u16 = opt(3).unwrap().parse()?;
            let downloads = PathBuf::from(opt(4).unwrap());
            let seconds: u64 = opt(5).unwrap_or_else(|| "60".into()).parse()?;
            std::fs::create_dir_all(&dir)?;
            let identity = Identity::load_or_create(&dir, "Rust-Bilgisayar")?;
            let peers = PeerStore::load(&dir)?;
            let settings = Settings::load(&dir, &downloads)?;
            let ui = Arc::new(FileHooks {
                dir: dir.clone(),
                received: Mutex::new(Vec::new()),
            });
            let core = Arc::new(Core::new(identity, peers, settings, ui.clone()));
            let (listener, actual) = bind_listener(port, false).await?;
            std::fs::write(dir.join("port.txt"), actual.to_string())?;
            let served = core.clone();
            tokio::spawn(async move {
                if let Err(e) = serve(served, listener, std::future::pending()).await {
                    eprintln!("sunucu hatası: {e:#}");
                }
            });
            println!("listening on {actual}");
            let started = Instant::now();
            while started.elapsed() < Duration::from_secs(seconds) {
                if ui.received.lock().unwrap().len() > 0 {
                    println!("received");
                    return Ok(());
                }
                tokio::time::sleep(Duration::from_millis(150)).await;
            }
            anyhow::bail!("süresi içinde dosya alınmadı");
        }
        _ => anyhow::bail!(
            "kullanım: interop <send-start|send|recv> ...\n  send-start <dir> <ip> <port>\n  send <dir> <ip> <port> <pin> <file>\n  recv <dir> <port> <download_dir> <seconds>"
        ),
    }
    Ok(())
}
