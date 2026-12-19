// SPDX-License-Identifier: GPL-3.0-or-later
//! Header and body are two callbacks of one OEM ProcessFrames invocation.
//! Keep initialized Rust data only. Address tokens identify that call and are
//! never converted back into pointers or dereferenced.

use crate::grace::FrameGrace;

#[derive(Default)]
pub(crate) struct Record {
    pub frame: FrameGrace,
    pub generation: u32,
    pub socket: usize,
    pub reader: usize,
    pub eligible: bool,
    pub reported: bool,
}

impl Record {
    pub(crate) fn matches(&self, socket: usize, reader: usize, generation: u32) -> bool {
        self.socket == socket && self.reader == reader && self.generation == generation
    }
}

struct Pending {
    owner: (usize, usize),
    record: Record,
}

// The link tracker has a current screen and a previous one. Allow two callers
// per screen during a handover. Never evict another live caller to gain grace.
pub(crate) struct Handoff([Option<Pending>; 4]);

impl Handoff {
    pub(crate) const fn new() -> Self {
        Self([const { None }; 4])
    }

    fn same(p: &Option<Pending>, owner: (usize, usize)) -> bool {
        p.as_ref().is_some_and(|p| p.owner == owner)
    }

    pub(crate) fn take(&mut self, owner: (usize, usize)) -> Option<Record> {
        let slot = self.0.iter_mut().find(|p| Self::same(p, owner))?;
        slot.take().map(|p| p.record)
    }

    /// A new header supersedes the previous header on the same call, even
    /// when the new read failed. A missing record leaves the OEM body reader in charge.
    pub(crate) fn finish(
        &mut self,
        owner: (usize, usize),
        record: Option<Record>,
        generation: impl Fn(usize) -> u32,
    ) {
        let prior = self.0.iter().position(|p| Self::same(p, owner));
        let Some(record) = record.filter(|r| r.generation != 0) else {
            if let Some(slot) = prior.and_then(|i| self.0.get_mut(i)) {
                *slot = None;
            }
            return;
        };
        let vacant = prior.or_else(|| {
            self.0.iter().position(|slot| {
                slot.as_ref()
                    .is_none_or(|p| generation(p.owner.0) != p.record.generation)
            })
        });
        if let Some(slot) = vacant.and_then(|i| self.0.get_mut(i)) {
            *slot = Some(Pending { owner, record });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn header(generation: u32, socket: usize, reader: usize) -> Record {
        Record {
            generation,
            socket,
            reader,
            eligible: true,
            ..Record::default()
        }
    }

    #[test]
    fn a_body_only_consumes_its_own_initialized_header_once() {
        let mut frames = Handoff::new();
        assert!(frames.take((100, 200)).is_none());
        let mut first = header(3, 7, 8);
        first.frame.got = 63;
        first.reported = true;
        frames.finish((100, 200), Some(first), |_| 3);
        assert!(frames.take((101, 200)).is_none());
        assert!(frames.take((100, 201)).is_none());
        let actual = frames.take((100, 200)).unwrap_or_default();
        assert!(actual.eligible && actual.reported && actual.frame.got == 63);
        assert!(actual.matches(7, 8, 3));
        assert!(!actual.matches(8, 8, 3));
        assert!(!actual.matches(7, 9, 3));
        assert!(!actual.matches(7, 8, 4));
        assert!(frames.take((100, 200)).is_none());
    }

    #[test]
    fn new_header_and_failure_invalidate_old_deadline() {
        let mut frames = Handoff::new();
        let owner = (10, 20);
        for generation in [10, 11] {
            frames.finish(owner, Some(header(generation, 7, 8)), |_| 10);
        }
        assert!(frames.take(owner).is_some_and(|r| r.generation == 11));
        frames.finish(owner, Some(header(12, 7, 8)), |_| 12);
        frames.finish(owner, None, |_| 12);
        assert!(frames.take(owner).is_none());
        frames.finish(owner, Some(Record::default()), |_| 12);
        assert!(frames.take(owner).is_none());
    }

    #[test]
    fn no_cross_frame_eviction_under_capacity_pressure() {
        let mut frames = Handoff::new();
        for i in 1..=5 {
            frames.finish((i, 1), Some(header(8, i, 2)), |_| 8);
        }
        assert!(frames.take((5, 1)).is_none());
        frames.finish(
            (6, 1),
            Some(header(9, 6, 2)),
            |s| if s == 2 { 9 } else { 8 },
        );
        assert!(frames.take((2, 1)).is_none());
        for i in [1, 3, 4, 6] {
            assert!(frames.take((i, 1)).is_some_and(|r| r.socket == i));
        }
    }
}
