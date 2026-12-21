// SPDX-License-Identifier: GPL-3.0-or-later
//! DCL1 and DCB1 share the reactor's read buffer. Only an incomplete
//! frame crosses a poll boundary, in storage owned by its own peer.

use d_climate_wire::{Protocol, HEADER_BYTES, MAX_PAYLOAD};
use std::io::{self, Read};

const READ_BYTES: usize = 4096;
const FRAME_BYTES: usize = HEADER_BYTES + MAX_PAYLOAD;
const CAPACITY: usize = READ_BYTES + FRAME_BYTES;
// A partial frame can finish on the first byte. All subsequent frames
// consume at least a complete header from the current socket read.
const END_SLOTS: usize = 1 + (READ_BYTES - 1) / HEADER_BYTES;
const _: () = assert!(CAPACITY <= u16::MAX as usize);

pub(super) struct FrameBatch {
    bytes: [u8; CAPACITY],
    ends: [u16; END_SLOTS],
}

impl FrameBatch {
    pub(super) fn new() -> Self {
        Self {
            bytes: [0; CAPACITY],
            ends: [0; END_SLOTS],
        }
    }

    /// Keep one read per peer per poll. Validate every available header
    /// before dispatching any frame, even when the final body is split.
    pub(super) fn read<'a>(
        &'a mut self,
        socket: &mut impl Read,
        protocol: Protocol,
        tail: &mut Vec<u8>,
    ) -> io::Result<impl Iterator<Item = &'a [u8]> + 'a> {
        let invalid = io::ErrorKind::InvalidData;
        let prefix = tail.len();
        if prefix >= FRAME_BYTES {
            return Err(invalid.into());
        }
        let n = socket.read(&mut self.bytes[prefix..prefix + READ_BYTES])?;
        if n == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        if n > READ_BYTES {
            return Err(invalid.into());
        }
        self.bytes[..prefix].copy_from_slice(tail);
        let data = &self.bytes[..prefix + n];
        let (mut cursor, mut count) = (0, 0);
        while data.len() - cursor >= HEADER_BYTES {
            let header = protocol
                .decode_header(&data[cursor..])
                .map_err(|_| invalid)?;
            let end = cursor + HEADER_BYTES + usize::from(header.len);
            if end > data.len() {
                break;
            }
            *self.ends.get_mut(count).ok_or(invalid)? = end as u16;
            count += 1;
            cursor = end;
        }
        tail.clear();
        tail.extend_from_slice(&data[cursor..]);
        Ok(self.ends[..count].iter().scan(0, move |start, &end| {
            let end = usize::from(end);
            let bytes = data.get(*start..end)?;
            *start = end;
            Some(bytes)
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use d_climate_wire::VERSION;

    fn frame(magic: &[u8; 4], size: usize, fill: u8) -> Vec<u8> {
        let mut data = magic.to_vec();
        data.extend([VERSION, 1]);
        data.extend((size as u16).to_le_bytes());
        data.resize(HEADER_BYTES + size, fill);
        data
    }

    #[test]
    fn every_split_between_a_maximum_frame_and_a_new_header_is_preserved() {
        let mut batch = FrameBatch::new();
        for (proto, magic) in [(Protocol::Dcl1, b"DCL1"), (Protocol::Dcb1, b"DCB1")] {
            let a = frame(magic, MAX_PAYLOAD, 0x71);
            let b = frame(magic, 3, 0x34);
            let packet = [a.as_slice(), b.as_slice()].concat();
            for cut in 1..packet.len() {
                let mut tail = Vec::new();
                let mut expected = [a.as_slice(), b.as_slice()].into_iter();
                for mut chunk in [&packet[..cut], &packet[cut..]] {
                    for part in batch.read(&mut chunk, proto, &mut tail).unwrap() {
                        assert_eq!(Some(part), expected.next());
                    }
                }
                assert!(expected.next().is_none() && tail.is_empty());
            }
        }
    }

    #[test]
    fn maximum_tail_and_maximum_frame_count_share_one_read() {
        let mut batch = FrameBatch::new();
        let mut tail = Vec::new();
        let a = frame(b"DCL1", MAX_PAYLOAD, 0x12);
        let b = frame(b"DCL1", 0, 0);
        let mut head = &a[..a.len() - 1];
        let rest = [&a[a.len() - 1..], b.repeat(END_SLOTS).as_slice()].concat();
        assert_eq!(
            batch
                .read(&mut head, Protocol::Dcl1, &mut tail)
                .unwrap()
                .count(),
            0
        );
        assert_eq!(tail.len(), FRAME_BYTES - 1);
        let mut stream = rest.as_slice();
        let mut frames = batch.read(&mut stream, Protocol::Dcl1, &mut tail).unwrap();
        assert_eq!(frames.next(), Some(a.as_slice()));
        assert_eq!(
            frames.inspect(|f| assert_eq!(*f, b.as_slice())).count(),
            END_SLOTS - 1
        );
        assert_eq!(tail, &b[..HEADER_BYTES - 1]);
        assert_eq!(
            batch
                .read(&mut stream, Protocol::Dcl1, &mut tail)
                .unwrap()
                .next(),
            Some(b.as_slice())
        );
        assert!(tail.is_empty() && stream.is_empty());
    }

    #[test]
    fn a_bad_header_cancels_the_whole_batch_before_dispatch() {
        let mut batch = FrameBatch::new();
        let valid = frame(b"DCB1", 1, 1);
        let mut version = valid.clone();
        version[4] ^= 1;
        for bad in [
            frame(b"DCL1", 1, 1),
            frame(b"DCB1", MAX_PAYLOAD + 1, 0),
            version,
        ] {
            let mut tail = Vec::new();
            let bytes = [valid.as_slice(), &bad[..HEADER_BYTES]].concat();
            let result = batch.read(&mut bytes.as_slice(), Protocol::Dcb1, &mut tail);
            assert_eq!(result.err().unwrap().kind(), io::ErrorKind::InvalidData);
        }
    }

    #[test]
    fn another_peer_and_a_would_block_cannot_replay_a_partial_input() {
        struct Busy;
        impl Read for Busy {
            fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
                Err(io::ErrorKind::WouldBlock.into())
            }
        }
        let mut batch = FrameBatch::new();
        let mut aa = Vec::new();
        let mut cp = Vec::new();
        let a = frame(b"DCL1", 8, 109);
        let b = frame(b"DCL1", 8, 13);
        assert_eq!(
            batch
                .read(&mut &a[..10], Protocol::Dcl1, &mut aa)
                .unwrap()
                .count(),
            0
        );
        assert_eq!(
            batch
                .read(&mut Busy, Protocol::Dcl1, &mut aa)
                .err()
                .unwrap()
                .kind(),
            io::ErrorKind::WouldBlock
        );
        assert_eq!(
            batch
                .read(&mut b.as_slice(), Protocol::Dcl1, &mut cp)
                .unwrap()
                .next(),
            Some(b.as_slice())
        );
        assert!(cp.is_empty());
        assert_eq!(aa, &a[..10]);
        assert_eq!(
            batch
                .read(&mut &a[10..], Protocol::Dcl1, &mut aa)
                .unwrap()
                .next(),
            Some(a.as_slice())
        );
        assert!(aa.is_empty());
        assert_eq!(
            batch
                .read(&mut &[][..], Protocol::Dcl1, &mut aa)
                .err()
                .unwrap()
                .kind(),
            io::ErrorKind::UnexpectedEof
        );
    }
}
