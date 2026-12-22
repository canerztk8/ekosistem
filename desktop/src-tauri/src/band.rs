//! Bildirim bandının sırası. Ekranda tek band vardır; yanıt bekleyen bir soru (eşleşme kodu,
//! kabul/ret) sonradan gelen bir bildirimle ezilmez, bildirim sırasını bekler.

use serde_json::{json, Value};
use std::collections::VecDeque;

/// Bekleyen en fazla bildirim; fazlasında en eskisi atılır.
const MAX_WAITING: usize = 8;

#[derive(Default)]
pub struct BandQueue {
    seq: u64,
    current: Option<Value>,
    waiting: VecDeque<Value>,
}

/// Band kapanınca yapılacak iş.
#[derive(Debug, PartialEq)]
pub enum Next {
    Show(Value),
    Close,
    /// Kapanan band zaten ekranda değildi (yerine yenisi gelmişti).
    Ignore,
}

fn mode(v: &Value) -> &str {
    v["mode"].as_str().unwrap_or("")
}

/// Kullanıcının yanıtlaması ya da okuyup yazması gereken bandlar.
fn is_question(v: &Value) -> bool {
    matches!(mode(v), "pairShow" | "pairVerify" | "accept")
}

impl BandQueue {
    /// Bandı ekler. Hemen gösterilecekse sıra numarası eklenmiş hâli döner.
    pub fn push(&mut self, mut payload: Value) -> Option<Value> {
        self.seq += 1;
        payload["seq"] = json!(self.seq);
        let show_now = match &self.current {
            None => true,
            Some(current) if !is_question(current) => true,
            // PIN girildi ya da yeni PIN istendi: ekrandaki PIN bandı işini bitirdi.
            Some(current) => {
                mode(current) == "pairShow" && matches!(mode(&payload), "pairShow" | "pairVerify")
            }
        };
        if show_now {
            self.current = Some(payload.clone());
            return Some(payload);
        }
        if self.waiting.len() >= MAX_WAITING {
            let oldest = self.waiting.iter().position(|v| !is_question(v)).unwrap_or(0);
            self.waiting.remove(oldest);
        }
        if is_question(&payload) {
            // Sorular bildirimlerden önce gelir.
            let at = self.waiting.iter().position(|v| !is_question(v)).unwrap_or(self.waiting.len());
            self.waiting.insert(at, payload);
        } else {
            self.waiting.push_back(payload);
        }
        None
    }

    pub fn current(&self) -> Option<&Value> {
        self.current.as_ref()
    }

    /// `seq` numaralı band kapandı.
    pub fn close(&mut self, seq: u64) -> Next {
        match &self.current {
            Some(c) if c["seq"].as_u64() == Some(seq) => self.advance(),
            _ => Next::Ignore,
        }
    }

    /// Sorunun yanıtı artık beklenmiyor (süre doldu ya da karşı taraf vazgeçti).
    pub fn retract(&mut self, request_id: &str) -> Next {
        self.waiting.retain(|v| v["requestId"].as_str() != Some(request_id));
        match &self.current {
            Some(c) if c["requestId"].as_str() == Some(request_id) => self.advance(),
            _ => Next::Ignore,
        }
    }

    fn advance(&mut self) -> Next {
        self.current = self.waiting.pop_front();
        match &self.current {
            Some(v) => Next::Show(v.clone()),
            None => Next::Close,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn shown(v: &Option<Value>) -> &str {
        v.as_ref().map(mode).unwrap_or("-")
    }

    #[test]
    fn notice_waits_for_an_open_question() {
        let mut q = BandQueue::default();
        let ask = q.push(json!({ "mode": "accept", "requestId": "r1" })).unwrap();
        assert!(q.push(json!({ "mode": "received" })).is_none());
        assert!(q.push(json!({ "mode": "accept", "requestId": "r2" })).is_none());
        // Önce ikinci soru, sonra bildirim.
        let Next::Show(second) = q.close(ask["seq"].as_u64().unwrap()) else { panic!() };
        assert_eq!(second["requestId"], "r2");
        let Next::Show(third) = q.retract("r2") else { panic!() };
        assert_eq!(mode(&third), "received");
        assert_eq!(q.close(third["seq"].as_u64().unwrap()), Next::Close);
        assert!(q.current().is_none());
    }

    #[test]
    fn late_close_does_not_hide_the_next_band() {
        let mut q = BandQueue::default();
        let first = q.push(json!({ "mode": "sent" })).unwrap();
        let second = q.push(json!({ "mode": "accept", "requestId": "r" }));
        assert_eq!(shown(&second), "accept");
        assert_eq!(q.close(first["seq"].as_u64().unwrap()), Next::Ignore);
        assert!(q.current().is_some());
    }

    #[test]
    fn verification_replaces_the_pin_band() {
        let mut q = BandQueue::default();
        q.push(json!({ "mode": "pairShow" })).unwrap();
        assert_eq!(shown(&q.push(json!({ "mode": "pairShow" }))), "pairShow");
        assert_eq!(shown(&q.push(json!({ "mode": "pairVerify", "requestId": "v" }))), "pairVerify");
        // Eşleşme sorusu varken başka bir PIN isteği soruyu ezmez.
        assert!(q.push(json!({ "mode": "pairShow" })).is_none());
    }

    #[test]
    fn waiting_list_is_bounded_and_keeps_questions() {
        let mut q = BandQueue::default();
        q.push(json!({ "mode": "accept", "requestId": "a" }));
        q.push(json!({ "mode": "accept", "requestId": "b" }));
        for _ in 0..50 {
            q.push(json!({ "mode": "received" }));
        }
        assert_eq!(q.waiting.len(), MAX_WAITING);
        assert_eq!(q.waiting[0]["requestId"], "b");
    }
}
