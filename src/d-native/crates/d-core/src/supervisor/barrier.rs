// SPDX-License-Identifier: GPL-3.0-or-later
use super::{
    Active, Boundary, Duration, Instant, RecvTimeoutError, atomic, io, logger, read, stream::Frame,
};

// Count both rings even when the tags of individual records are filtered out.
// A main marker alone must never release system's old generation (or vice versa).
const WAIT: Duration = Duration::from_millis(150);
const POST_LIMIT: usize = 256 * 1024;

impl Active<'_> {
    pub(super) fn collect_barrier(&mut self) -> io::Result<bool> {
        let request = self.rt.run.join("collect.request");
        let row = read(&request);
        let Some((word, owner)) = row.trim_end().split_once(' ') else {
            return Ok(false);
        };
        let Some((mode, serial)) = word.split_once(':') else {
            return Ok(false);
        };
        let always = mode == "always";
        if (!always && mode != "manual")
            || serial.is_empty()
            || !serial.bytes().all(|b| b.is_ascii_digit() || b == b'-')
            || !self.rt.collecting()
            || read(&self.rt.run.join("lock/owner")).trim_end() != owner
            || read(&self.seg.dir.join("seg.meta"))
                .lines()
                .any(|line| line == "ring_gap=1")
            || self
                .basic
                .as_ref()
                .is_none_or(|f| !f.admitted().into_iter().all(|seen| seen))
            || self
                .detail
                .as_ref()
                .is_some_and(|f| !f.admitted().into_iter().all(|seen| seen))
        {
            return Ok(false);
        }
        let boundary = Boundary::new(&format!("collect:{serial}"));
        if boundary.write().is_err() {
            return Ok(false);
        }
        let mut seen = [0u64; 2];
        let mut post = Vec::<Frame>::new();
        let mut post_bytes = 0usize;
        let deadline = Instant::now() + WAIT;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() || self.rt.stopping() {
                break;
            }
            let frame = match self.pump.rx.recv_timeout(remaining) {
                Ok(frame) => frame?,
                Err(RecvTimeoutError::Timeout) => break,
                Err(RecvTimeoutError::Disconnected) => {
                    return Err(io::Error::other("barrier logger EOF"));
                }
            };
            let ring = usize::from(frame.ring == logger::RingId::System);
            let marker = [&boundary.main, &boundary.system][ring];
            if frame.epoch.as_ref().is_some_and(|(pid, message)| {
                *pid == std::process::id() as i32 && message.as_slice() == marker.as_bytes()
            }) {
                seen[ring] = frame.sequence;
                if seen[0] != 0 && seen[1] != 0 {
                    let current = read(&request);
                    if current == row && self.rt.collecting() && !self.rt.stopping() {
                        let generation = self.seg.name.clone();
                        if always {
                            self.rotate_at(format!("{}|0", self.rt.now()), true)?;
                            for frame in post {
                                self.forward(&frame)?;
                            }
                        } else {
                            self.finish_segment()?;
                            // The collect worker can now proceed on a definitive
                            // manual close. Nothing after either fence belongs to G.
                            self.owner.unpublish("dfilter.pid")?;
                        }
                        atomic(
                            &self.rt.run.join("collect.ack"),
                            format!(
                                "{word} {} {generation} {} {}\n",
                                self.owner.id.trim_end(),
                                seen[0],
                                seen[1],
                            )
                            .as_bytes(),
                        )?;
                        return Ok(!always);
                    }
                    break;
                }
            } else if seen[ring] == 0 {
                self.forward(&frame)?;
            } else {
                post_bytes += frame.line.len();
                post.push(frame);
                if post_bytes > POST_LIMIT {
                    break;
                }
            }
        }
        // The caller will fall back to the stop/drain protocol. Re-admit
        // buffered records before honoring that request.
        for frame in post {
            self.forward(&frame)?;
        }
        Ok(false)
    }
}
