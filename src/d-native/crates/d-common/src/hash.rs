// SPDX-License-Identifier: GPL-3.0-or-later
/// IEEE 802.3 반사형 CRC-32.
pub fn crc32(bytes: &[u8]) -> u32 {
    let mut crc = !0u32;
    for &byte in bytes {
        crc ^= u32::from(byte);
        for _ in 0..8 {
            crc = (crc >> 1) ^ (0xedb88320 & 0u32.wrapping_sub(crc & 1));
        }
    }
    !crc
}

// FIPS 180-4, 기존 어셈블리 슬롯 포터와 같은 상수.
const K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

fn block(state: &mut [u32; 8], data: &[u8; 64]) {
    let mut words = [0u32; 16];
    for (dst, word) in words.iter_mut().zip(data.as_chunks::<4>().0) {
        *dst = u32::from_be_bytes(*word);
    }
    let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = *state;
    for (i, k) in K.into_iter().enumerate() {
        // W[i-16], W[i-15], W[i-7], W[i-2] share a 16-word ring.
        let at = |offset: usize| words.get(i.wrapping_add(offset) & 15).copied().unwrap_or_default();
        let mut w = at(0);
        if i >= 16 {
            let x = at(1);
            let y = at(14);
            let delta0 = x.rotate_right(7) ^ x.rotate_right(18) ^ (x >> 3);
            let delta1 = y.rotate_right(17) ^ y.rotate_right(19) ^ (y >> 10);
            w = w.wrapping_add(delta0).wrapping_add(at(9)).wrapping_add(delta1);
            if let Some(slot) = words.get_mut(i & 15) {
                *slot = w;
            }
        }
        let sigma1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
        let sigma0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
        let t1 = h
            .wrapping_add(sigma1)
            .wrapping_add((e & f) ^ (!e & g))
            .wrapping_add(k)
            .wrapping_add(w);
        let t2 = sigma0.wrapping_add((a & b) ^ (a & c) ^ (b & c));
        [a, b, c, d, e, f, g, h] = [t1.wrapping_add(t2), a, b, c, d.wrapping_add(t1), e, f, g];
    }
    for (dst, v) in state.iter_mut().zip([a, b, c, d, e, f, g, h]) {
        *dst = dst.wrapping_add(v);
    }
}

/// Complete blocks only. Pass the final unaligned bytes once to finish().
pub struct Sha256Blocks {
    state: [u32; 8],
    bytes: u64,
}

impl Default for Sha256Blocks {
    fn default() -> Self {
        Self {
            state: [
                0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
            ],
            bytes: 0,
        }
    }
}

impl Sha256Blocks {
    pub fn update(&mut self, blocks: &[[u8; 64]]) {
        for full in blocks {
            block(&mut self.state, full);
        }
        self.bytes = self.bytes.wrapping_add((blocks.len() as u64).wrapping_mul(64));
    }

    pub fn finish(mut self, data: &[u8]) -> [u8; 32] {
        let (blocks, rest) = data.as_chunks::<64>();
        self.update(blocks);
        let len = self.bytes.wrapping_add(rest.len() as u64);
        finalize(self.state, rest, len)
    }
}

pub fn sha256(data: &[u8]) -> [u8; 32] {
    Sha256Blocks::default().finish(data)
}

fn finalize(mut state: [u32; 8], rest: &[u8], len: u64) -> [u8; 32] {
    let mut tail = [0u8; 64];
    for (dst, &b) in tail.iter_mut().zip(rest) {
        *dst = b;
    }
    if let Some(byte) = tail.get_mut(rest.len()) {
        *byte = 0x80;
    }
    if rest.len() >= 56 {
        block(&mut state, &tail);
        tail.fill(0);
    }
    for (dst, b) in tail
        .iter_mut()
        .skip(56)
        .zip(len.wrapping_mul(8).to_be_bytes())
    {
        *dst = b;
    }
    block(&mut state, &tail);
    let mut out = [0u8; 32];
    for (word, v) in out.as_chunks_mut::<4>().0.iter_mut().zip(state) {
        *word = v.to_be_bytes();
    }
    out
}
