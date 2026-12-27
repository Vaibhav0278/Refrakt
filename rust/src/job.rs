use std::io::{self, Read, Write};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};

/// Progress counters and a cancel flag shared between a worker and the UI.
#[derive(Default)]
pub struct Job {
    cancelled: AtomicBool,
    pub done_bytes: AtomicU64,
    pub total_bytes: AtomicU64,
    pub done_items: AtomicU64,
}

impl Job {
    pub fn cancel(&self) {
        self.cancelled.store(true, Relaxed);
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Relaxed)
    }

    pub fn check(&self) -> io::Result<()> {
        if self.is_cancelled() {
            Err(io::Error::new(io::ErrorKind::Interrupted, CANCELLED))
        } else {
            Ok(())
        }
    }

    pub fn item_done(&self) {
        self.done_items.fetch_add(1, Relaxed);
    }

    /// `io::copy` with progress reporting and cancellation between chunks.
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
