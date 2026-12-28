use std::io::{self, Read, Write};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::sync::Mutex;
use std::time::Duration;

use crate::list::Entry;

/// Progress counters and pause/cancel flags shared between a worker and the UI.
#[derive(Default)]
pub struct Job {
    cancelled: AtomicBool,
    paused: AtomicBool,
    kept: AtomicBool,
    matches: Mutex<Vec<Entry>>,
    pub done_bytes: AtomicU64,
    pub total_bytes: AtomicU64,
    pub done_items: AtomicU64,
}

impl Job {
    pub fn found(&self, entry: Entry) {
        self.matches
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push(entry);
    }

    /// Search results not yet collected.
    pub fn take_found(&self) -> Vec<Entry> {
        std::mem::take(&mut *self.matches.lock().unwrap_or_else(|e| e.into_inner()))
    }

    pub fn cancel(&self) {
        self.cancelled.store(true, Relaxed);
    }

    /// Cancel because the system says so: keep everything made so far.
    pub fn stop(&self) {
        self.kept.store(true, Relaxed);
        self.cancel();
    }

    /// The user asked to cancel, so unfinished output may be removed.
    pub fn is_abandoned(&self) -> bool {
        self.is_cancelled() && !self.kept.load(Relaxed)
    }

    pub fn set_paused(&self, paused: bool) {
        self.paused.store(paused, Relaxed);
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Relaxed)
    }

    /// Called between units of work: waits while paused, fails once cancelled.
    pub fn check(&self) -> io::Result<()> {
        while self.paused.load(Relaxed) && !self.is_cancelled() {
            std::thread::sleep(Duration::from_millis(50));
        }
        if self.is_cancelled() {
            Err(io::Error::new(io::ErrorKind::Interrupted, CANCELLED))
        } else {
            Ok(())
        }
    }

    pub fn item_done(&self) {
        self.done_items.fetch_add(1, Relaxed);
    }

    /// `io::copy` with progress reporting, pausing and cancellation between chunks.
    pub fn pump(&self, from: &mut impl Read, to: &mut impl Write) -> io::Result<()> {
        let mut buf = vec![0u8; 256 * 1024];
        loop {
            self.check()?;
            let n = match from.read(&mut buf) {
                Ok(0) => return Ok(()),
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            };
            to.write_all(&buf[..n])?;
            self.done_bytes.fetch_add(n as u64, Relaxed);
        }
    }
}

pub const CANCELLED: &str = "cancelled";
