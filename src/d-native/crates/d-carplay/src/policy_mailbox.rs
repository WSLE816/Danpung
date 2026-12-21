// SPDX-License-Identifier: GPL-3.0-or-later
//! JNI 입력 버퍼 수명과 독립적으로 DCP2 정책 한 건을 원자적으로 게시한다.
use crate::policy::{Policy, PolicyError};
use d_kitkat_rt::SeqLock;

const HEADER: usize = 24;
const MAX_BYTES: usize = HEADER + 480;
const WORDS: usize = MAX_BYTES / 4;

pub struct PolicyMailbox(SeqLock<[u32; WORDS]>);
pub struct Snapshot([u8; MAX_BYTES]);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ReadError {
    Empty,
    Busy,
}

/// 경합은 이전 세션 정책을 유지한다. 미게시 또는 명시적인 빈 정책은 승인을 철회한다.
pub fn session_policy(read: Result<Policy, ReadError>, previous: Option<Policy>) -> Option<Policy> {
    match read {
        Ok(policy) => Some(policy),
        Err(ReadError::Busy) => previous,
        Err(ReadError::Empty) => None,
    }
}

pub enum PublishError {
    Invalid(PolicyError),
    Busy,
}

impl Default for PolicyMailbox {
    fn default() -> Self {
        Self(SeqLock::new([0; WORDS]))
    }
}

impl PolicyMailbox {
    /// 게시자가 겹치면 대기하지 않고 Busy를 반환한다. 실패한 입력은 기존 값을 보존한다.
    pub fn publish(&self, bytes: &[u8]) -> Result<(), PublishError> {
        Policy::parse(bytes).map_err(PublishError::Invalid)?;
        let mut words = [0; WORDS];
        let (full, rem) = bytes.as_chunks::<4>();
        for (dest, &chunk) in words.iter_mut().zip(full) {
            *dest = u32::from_le_bytes(chunk);
        }
        if !rem.is_empty() {
            if let Some(dest) = words.get_mut(full.len()) {
                let mut word = [0; 4];
                for (a, &b) in word.iter_mut().zip(rem) {
                    *a = b;
                }
                *dest = u32::from_le_bytes(word);
            }
        }
        self.0
            .try_publish(words)
            .then_some(())
            .ok_or(PublishError::Busy)
    }

    pub fn latest(&self) -> Result<Snapshot, ReadError> {
        let words = self.0.read_bounded(3).ok_or(ReadError::Busy)?;
        if words.first() == Some(&0) {
            return Err(ReadError::Empty);
        }
        let mut bytes = [0; MAX_BYTES];
        for (dest, word) in bytes.as_chunks_mut::<4>().0.iter_mut().zip(words) {
            *dest = word.to_le_bytes();
        }
        Ok(Snapshot(bytes))
    }

    pub fn policy(&self) -> Result<Policy, ReadError> {
        self.latest()?.policy().map(|(p, _)| p).map_err(|_| ReadError::Empty)
    }
}

impl Snapshot {
    pub fn policy(&self) -> Result<(Policy, &str), PolicyError> {
        let [lo, hi] = *self
            .0
            .get(22..HEADER)
            .and_then(|v| v.first_chunk::<2>())
            .ok_or(PolicyError::Length)?;
        let end = HEADER.saturating_add(usize::from(u16::from_le_bytes([lo, hi])));
        Policy::parse(self.0.get(..end).ok_or(PolicyError::Length)?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failed_input_preserves_snapshot_and_borrowed_paths_do_not_change() -> Result<(), &'static str>
    {
        let mailbox = PolicyMailbox::default();
        let mut frame = *b"2PCD\x02\x02\x00\xff\x00\x00\x00\x00\x00\x05\x07\x00\x00\x00\x00\x00\x00\xff\x03\x00/aa";
        assert!(matches!(mailbox.latest(), Err(ReadError::Empty)));
        assert!(mailbox.publish(&frame).is_ok());
        let first = mailbox.latest().map_err(|_| "첫 게시 누락")?;
        assert!(mailbox.publish(&frame[..24]).is_err());
        assert_eq!(
            mailbox
                .latest().ok()
                .and_then(|v| v.policy().map(|(_, p)| p == "/aa").ok()),
            Some(true)
        );
        frame[26] = b'b';
        assert!(mailbox.publish(&frame).is_ok());
        assert!(matches!(first.policy(), Ok((_, "/aa"))));
        assert_eq!(
            mailbox
                .latest().ok()
                .and_then(|v| v.policy().map(|(_, p)| p == "/ab").ok()),
            Some(true)
        );
        Ok(())
    }

    #[test]
    fn busy_preserves_admitted_session_until_policy_is_revoked() {
        use crate::policy::{Mode, SessionLatch};
        use core::sync::atomic::{AtomicBool, Ordering};
        use std::{thread, time::{Duration, Instant}};
        let frame = *b"2PCD\x02\x02\x00\xff\x00\x00\x00\x00\x80\x07\x06\x00\x00\x00\x00\x00\x00\xff\x03\x00/aa";
        let mailbox = PolicyMailbox::default();
        assert!(mailbox.publish(&frame).is_ok());
        let previous = mailbox.policy().ok();
        let mut latch = SessionLatch::new();
        if let Some(p) = previous { latch.on_info(&p, true, true); }
        assert_eq!(latch.mode(), Mode::S2);
        let done = AtomicBool::new(false);
        let contested = thread::scope(|scope| {
            scope.spawn(|| {
                while !done.load(Ordering::Acquire) {
                    assert!(mailbox.publish(&frame).is_ok());
                }
            });
            let start = Instant::now();
            let result = loop {
                let read = mailbox.policy();
                if read == Err(ReadError::Busy) || start.elapsed() >= Duration::from_secs(5) { break read; }
                thread::yield_now();
            };
            done.store(true, Ordering::Release);
            result
        });
        assert_eq!(contested, Err(ReadError::Busy));
        latch.restrict(session_policy(contested, previous).as_ref());
        assert_eq!(latch.mode(), Mode::S2);
        latch.restrict(session_policy(Err(ReadError::Empty), previous).as_ref());
        assert_eq!(latch.mode(), Mode::S0);
    }
}
