// SPDX-License-Identifier: GPL-3.0-or-later
//! A bounded, lazily allocated 60-second window. Kernel rows stay binary in
//! RAM, with no path to a file writer. Only the retrospective filters can
//! render a snapshot. Commit a page before sharing it with the worker.

use crate::sys::logger::{Entry, RingId};
use std::{collections::VecDeque, sync::Arc};

pub(super) const WINDOW_MS: u32 = 60_000;
const PAGE: usize = 32 * 1024;
const PAGES: usize = 96;
const PREFIX: usize = 4 + 2;
const ENTRY: usize = 1 + 1 + 4 * 4 + 2;
const MAX_RECORD: usize = 4608;
const TEXT: u8 = 0; // priorities for logger_entry are 2..=8

#[derive(Clone, Copy)]
pub(super) enum Record<'a> {
    Kernel(Entry<'a>),
    Threadtime(&'a [u8]),
}

impl Record<'_> {
    fn len(self) -> Option<usize> {
        let n = match self {
            Self::Kernel(e) => ENTRY
                .checked_add(e.tag.len())?
                .checked_add(e.message.len())?,
            Self::Threadtime(line) => line.len().checked_add(1)?,
        };
        (n <= MAX_RECORD).then_some(n)
    }

    // Called with room for the entire row, after bounding both slice lengths.
    fn append(self, dst: &mut Vec<u8>) {
        match self {
            Self::Threadtime(line) => {
                dst.push(TEXT);
                dst.extend_from_slice(line);
            }
            Self::Kernel(e) => {
                dst.push(e.priority);
                dst.push(u8::from(e.ring == RingId::System));
                dst.extend_from_slice(&e.sec.to_le_bytes());
                dst.extend_from_slice(&e.nsec.to_le_bytes());
                dst.extend_from_slice(&e.pid.to_le_bytes());
                dst.extend_from_slice(&e.tid.to_le_bytes());
                dst.extend_from_slice(&(e.tag.len() as u16).to_le_bytes());
                dst.extend_from_slice(e.tag);
                dst.extend_from_slice(e.message);
            }
        }
    }
}

fn take<'a, const N: usize>(src: &mut &'a [u8]) -> Option<&'a [u8; N]> {
    let (item, rest) = src.split_first_chunk()?;
    *src = rest;
    Some(item)
}

fn decode(mut row: &[u8]) -> Option<Record<'_>> {
    let &[priority] = take(&mut row)?;
    if priority == TEXT {
        return Some(Record::Threadtime(row));
    }
    let ring = match take(&mut row)? {
        [0] => RingId::Main,
        [1] => RingId::System,
        _ => return None,
    };
    let sec = i32::from_le_bytes(*take(&mut row)?);
    let nsec = u32::from_le_bytes(*take(&mut row)?);
    let pid = i32::from_le_bytes(*take(&mut row)?);
    let tid = i32::from_le_bytes(*take(&mut row)?);
    let len = u16::from_le_bytes(*take(&mut row)?);
    let (tag, message) = row.split_at_checked(usize::from(len))?;
    Some(Record::Kernel(Entry {
        ring,
        sec,
        nsec,
        pid,
        tid,
        priority,
        tag,
        message,
    }))
}

#[derive(Default)]
struct Page {
    bytes: Vec<u8>,
    last: u32,
}

impl Page {
    fn rows(&self) -> impl Iterator<Item = (u32, Record<'_>)> {
        let mut raw = self.bytes.as_slice();
        std::iter::from_fn(move || {
            let at = u32::from_le_bytes(*take(&mut raw)?);
            let n = u16::from_le_bytes(*take(&mut raw)?);
            let (row, tail) = raw.split_at_checked(usize::from(n))?;
            raw = tail;
            Some((at, decode(row)?))
        })
    }
}

pub(super) struct Window {
    pub at: u32,
    pub truncated: bool,
    pages: VecDeque<Arc<Page>>,
}

impl Window {
    pub fn rows(&self) -> impl Iterator<Item = (u32, Record<'_>)> {
        self.pages
            .iter()
            .flat_map(|p| p.rows())
            .filter(|(at, _)| self.at.wrapping_sub(*at) <= WINDOW_MS)
    }
}

#[derive(Default)]
pub(super) struct Ring {
    sealed: VecDeque<Arc<Page>>,
    current: Page,
    spare: Option<Vec<u8>>,
    lost: Option<u32>,
}

impl Ring {
    fn seal(&mut self) {
        if !self.current.bytes.is_empty() {
            self.sealed
                .push_back(Arc::new(std::mem::take(&mut self.current)));
        }
    }

    fn retire(&mut self, now: u32) {
        while let Some(page) = self.sealed.front() {
            if now.wrapping_sub(page.last) <= WINDOW_MS {
                if self.sealed.len() < PAGES {
                    break;
                }
                self.lost = Some(page.last);
            }
            let Some(page) = self.sealed.pop_front() else {
                break;
            };
            if self.spare.is_none() {
                // An in-flight snapshot owns its immutable old pages until
                // publication. Only recycle a page no other thread can see.
                if let Ok(mut page) = Arc::try_unwrap(page) {
                    page.bytes.clear();
                    self.spare = Some(page.bytes);
                }
            }
        }
    }

    pub fn push(&mut self, now: u32, record: Record<'_>) {
        let Some(n) = record.len() else {
            self.lost = Some(now);
            return;
        };
        if now.wrapping_sub(self.current.last) > WINDOW_MS {
            self.current.bytes.clear();
        }
        if self.current.bytes.len() + PREFIX + n > PAGE {
            self.seal();
        }
        self.retire(now);
        if self.current.bytes.capacity() < PAGE {
            self.current.bytes = self.spare.take().unwrap_or_default();
            if self.current.bytes.capacity() < PAGE
                && self.current.bytes.try_reserve_exact(PAGE).is_err()
            {
                self.lost = Some(now);
                return;
            }
        }
        self.current.last = now;
        let bytes = &mut self.current.bytes;
        bytes.extend_from_slice(&now.to_le_bytes());
        bytes.extend_from_slice(&(n as u16).to_le_bytes());
        record.append(bytes);
    }

    pub fn window(&mut self, now: u32) -> Window {
        self.seal();
        Window {
            at: now,
            truncated: self.lost.is_some_and(|t| now.wrapping_sub(t) <= WINDOW_MS),
            pages: self.sealed.clone(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn text(w: &Window) -> Vec<String> {
        w.rows()
            .map(|(_, r)| match r {
                Record::Threadtime(t) => String::from_utf8_lossy(t).into_owned(),
                _ => panic!("expected text"),
            })
            .collect()
    }

    #[test]
    fn includes_the_exact_last_minute_even_inside_a_shared_page_and_at_wrap() {
        for start in [0u32, u32::MAX - 30_000] {
            let mut ring = Ring::default();
            for (offset, row) in [
                (0, b"pre".as_slice()),
                (1, b"edge"),
                (59_998, b"old"),
                (60_001, b"event"),
            ] {
                ring.push(start.wrapping_add(offset), Record::Threadtime(row));
            }
            let first = ring.window(start.wrapping_add(60_001));
            assert!(!first.truncated);
            assert_eq!(text(&first), ["edge", "old", "event"]);
            ring.push(start.wrapping_add(61_000), Record::Threadtime(b"later"));
            let next = ring.window(start.wrapping_add(61_000));
            assert_eq!(text(&next), ["old", "event", "later"]);
            assert_eq!(text(&first), ["edge", "old", "event"]);
            ring.push(start.wrapping_add(200_000), Record::Threadtime(b"wake"));
            assert_eq!(text(&ring.window(start.wrapping_add(200_000))), ["wake"]);
        }
    }

    #[test]
    fn high_rate_is_bounded_and_snapshots_are_immutable() {
        let mut ring = Ring::default();
        ring.push(1, Record::Threadtime(b"keep"));
        let before = ring.window(1);
        for i in 2..4000 {
            ring.push(i, Record::Threadtime(&[b'a'; 4050]));
        }
        assert!(ring.current.bytes.capacity() <= PAGE);
        assert!(ring.sealed.len() < PAGES);
        ring.push(4000, Record::Threadtime(b"trigger"));
        let extreme = ring.window(4000);
        assert!(extreme.truncated);
        assert_eq!(extreme.pages.len(), PAGES);
        assert_eq!(extreme.rows().last().unwrap().0, 4000);
        assert_eq!(text(&before), ["keep"]);
        ring.push(70000, Record::Threadtime(b"next"));
        let recovered = ring.window(70000);
        assert!(!recovered.truncated);
        assert_eq!(text(&recovered), ["next"]);
        assert_eq!(extreme.rows().last().unwrap().0, 4000);
    }

    #[test]
    fn preserves_binary_fields_and_does_not_accept_oversized_input() {
        let e = Entry {
            ring: RingId::System,
            pid: 139,
            tid: 671,
            sec: 1_820_000_000,
            nsec: 463_000_000,
            priority: 5,
            tag: b"Test",
            message: b"ab\ncd\xfe",
        };
        let mut ring = Ring::default();
        ring.push(3, Record::Threadtime(&[42; MAX_RECORD + 1]));
        ring.push(4, Record::Kernel(e));
        let w = ring.window(4);
        assert!(w.truncated);
        let [(t, Record::Kernel(got))] = w.rows().collect::<Vec<_>>()[..] else {
            panic!("bad decoded row")
        };
        assert_eq!(t, 4);
        assert_eq!(
            (
                got.sec,
                got.nsec,
                got.pid,
                got.tid,
                got.priority,
                got.ring,
                got.tag,
                got.message
            ),
            (e.sec, e.nsec, e.pid, e.tid, e.priority, e.ring, e.tag, e.message)
        );
        for n in 0..ENTRY {
            assert!(decode(&[4; ENTRY][..n]).is_none());
        }
    }
}
