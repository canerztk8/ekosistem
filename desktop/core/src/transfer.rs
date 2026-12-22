//! Aktarımın ortak parçaları: akış sırasında SHA-256 hesaplama ve diske akışla yazma.

use crate::protocol::FileDesc;
use crate::util::{sanitize_file_name, unique_file_name};
use futures_util::{Stream, StreamExt};
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::task::{ready, Context, Poll};
use std::io;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};

/// Kullanıcı gönderimi iptal etti.
#[derive(Debug, Clone, Copy)]
pub struct Cancelled;

impl std::fmt::Display for Cancelled {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("transfer cancelled")
    }
}

impl std::error::Error for Cancelled {}

/// Gönderimin kullanıcı tarafından iptal edilmesini sağlayan bayrak. Akışı okuyan taraf
/// her okumada kontrol eder; bayrak kalkınca okuma hata verir ve istek gövdesi kesilir.
#[derive(Clone, Default)]
pub struct CancelFlag(Arc<AtomicBool>);

impl CancelFlag {
    pub fn cancel(&self) {
        self.0.store(true, Ordering::Relaxed);
    }

    pub fn is_cancelled(&self) -> bool {
        self.0.load(Ordering::Relaxed)
    }

    /// İptal edilene dek bekler; `select!` ile süren isteği kesmek için kullanılır.
    pub async fn cancelled(&self) {
        while !self.is_cancelled() {
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
        }
    }

    /// İptal edildiyse hata döner.
    pub fn check(&self) -> anyhow::Result<()> {
        if self.is_cancelled() {
            Err(anyhow::Error::new(Cancelled))
        } else {
            Ok(())
        }
    }
}

/// Yazarken özet hesaplayan yazıcı. `into_parts` ile dosya, özet ve bayt sayısı döner.
pub struct HashingWriter<W> {
    inner: W,
    hasher: Sha256,
    written: u64,
}

impl<W> HashingWriter<W> {
    pub fn new(inner: W) -> Self {
        Self {
            inner,
            hasher: Sha256::new(),
            written: 0,
        }
    }

    pub fn into_parts(self) -> (W, String, u64) {
        (
            self.inner,
            hex::encode(self.hasher.finalize()),
            self.written,
        )
    }
}

impl<W: AsyncWrite + Unpin> AsyncWrite for HashingWriter<W> {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        let n = ready!(Pin::new(&mut self.inner).poll_write(cx, buf))?;
        self.hasher.update(&buf[..n]);
        self.written += n as u64;
        Poll::Ready(Ok(n))
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}

/// Okurken özet hesaplayan okuyucu. Özet ve sayaç `Arc` üzerinden çağıranla paylaşılır;
/// böylece okuyucu bir isteğe taşındıktan sonra da sonuç okunabilir.
pub struct HashingReader<R> {
    inner: R,
    hasher: Arc<Mutex<Sha256>>,
    read: Arc<AtomicU64>,
    on_progress: Option<Box<dyn FnMut(u64) + Send>>,
    cancel: Option<CancelFlag>,
}

impl<R> HashingReader<R> {
    pub fn new(
        inner: R,
        hasher: Arc<Mutex<Sha256>>,
        read: Arc<AtomicU64>,
        on_progress: Option<Box<dyn FnMut(u64) + Send>>,
    ) -> Self {
        Self {
            inner,
            hasher,
            read,
            on_progress,
            cancel: None,
        }
    }

    pub fn with_cancel(mut self, cancel: CancelFlag) -> Self {
        self.cancel = Some(cancel);
        self
    }
}

impl<R: AsyncRead + Unpin> AsyncRead for HashingReader<R> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if let Some(cancel) = self.cancel.as_ref() {
            if cancel.is_cancelled() {
                // Gövde akışı hata verir; istemci isteği keser.
                return Poll::Ready(Err(io::Error::other(Cancelled)));
            }
        }
        let before = buf.filled().len();
        ready!(Pin::new(&mut self.inner).poll_read(cx, buf))?;
        let n = buf.filled().len() - before;
        if n > 0 {
            self.hasher.lock().unwrap().update(&buf.filled()[before..]);
            let total = self.read.fetch_add(n as u64, Ordering::Relaxed) + n as u64;
            if let Some(cb) = self.on_progress.as_mut() {
                cb(total);
            }
        }
        Poll::Ready(Ok(()))
    }
}

pub fn new_shared_hasher() -> (Arc<Mutex<Sha256>>, Arc<AtomicU64>) {
    (
        Arc::new(Mutex::new(Sha256::new())),
        Arc::new(AtomicU64::new(0)),
    )
}

pub fn hasher_digest(hasher: &Arc<Mutex<Sha256>>) -> String {
    hex::encode(hasher.lock().unwrap().clone().finalize())
}

/// Yarım dosyanın yolu (`ad.ekosistem-part`). Uzantı uygulamaya özgüdür; `.part` tarayıcıların
/// da kullandığı bir ad olduğu için indirme klasörü değiştirilirse yanlışlıkla silinmesin.
pub fn part_path_for(final_path: &Path) -> PathBuf {
    let mut s = final_path.as_os_str().to_os_string();
    s.push(".");
    s.push(crate::server::PART_EXT);
    PathBuf::from(s)
}

#[derive(Clone, Debug)]
pub struct ReceivedFile {
    pub path: PathBuf,
    pub name: String,
    pub size: u64,
    pub sha256: String,
}

/// Gövde akışını `dir` içine yazar: önce `.part`, boyut ve özet kontrolünden sonra asıl ad.
/// `overwrite` verilirse (yeniden deneme) aynı dosyanın üzerine yazar.
pub async fn receive_file<S>(
    mut stream: S,
    dir: &Path,
    desc: &FileDesc,
    overwrite: Option<PathBuf>,
) -> anyhow::Result<ReceivedFile>
where
    S: Stream<Item = Result<bytes::Bytes, axum::Error>> + Unpin,
{
    let is_overwrite = overwrite.is_some();
    let final_path = overwrite
        .unwrap_or_else(|| dir.join(unique_file_name(dir, &sanitize_file_name(&desc.name))));
    let part_path = part_path_for(&final_path);
    let file = tokio::fs::File::create(&part_path).await?;
    let mut writer =
        HashingWriter::new(tokio::io::BufWriter::with_capacity(256 * 1024, file));

    let mut received: u64 = 0;
    let result: anyhow::Result<()> = async {
        while let Some(chunk) = stream.next().await {
            let chunk = chunk?;
            // Bildirilen boyut aşılırsa akışın kalanı okunmaz; disk yükleninceye dek beklenmez.
            if desc.size > 0 && received + chunk.len() as u64 > desc.size {
                anyhow::bail!("size mismatch: expected {} bytes, received more", desc.size);
            }
            tokio::io::AsyncWriteExt::write_all(&mut writer, &chunk).await?;
            received += chunk.len() as u64;
        }
        tokio::io::AsyncWriteExt::flush(&mut writer).await?;
        Ok(())
    }
    .await;

    let (inner, sha256, written) = writer.into_parts();
    drop(inner);
    if let Err(e) = result {
        let _ = tokio::fs::remove_file(&part_path).await;
        return Err(e);
    }
    if desc.size > 0 && written != desc.size {
        let _ = tokio::fs::remove_file(&part_path).await;
        anyhow::bail!("size mismatch: expected {} bytes, received {}", desc.size, written);
    }
    if is_overwrite {
        let _ = tokio::fs::remove_file(&final_path).await;
    }
    tokio::fs::rename(&part_path, &final_path).await?;
    let name = final_path
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_else(|| desc.name.clone());
    Ok(ReceivedFile {
        path: final_path,
        name,
        size: written,
        sha256,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::AsyncWriteExt;

    #[tokio::test]
    async fn hashing_writer_matches_sha256() {
        let mut w = HashingWriter::new(Vec::new());
        w.write_all(b"merhaba").await.unwrap();
        let (_, hash, n) = w.into_parts();
        assert_eq!(hash, crate::util::sha256_hex(b"merhaba"));
        assert_eq!(n, 7);
    }
}
