// SPDX-License-Identifier: GPL-3.0-or-later
use d_common::{crc32, sha256, zeroize, Error, ExitCode, Safe, Sha256Blocks};

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}
#[test]
fn known_answers() {
    assert_eq!(crc32(b"123456789"), 0xcbf43926);
    assert_eq!(crc32(b""), 0);
    assert_eq!(
        hex(&sha256(b"abc")),
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    );
    assert_eq!(
        hex(&sha256(b"")),
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    );
    let b = b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";
    assert_eq!(
        hex(&sha256(b)),
        "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
    );
    assert_eq!(
        hex(&sha256(&[b'a'; 64])),
        "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb"
    );
}
#[test]
fn streaming_sha256_crosses_block_and_padding_boundaries() -> Result<(), &'static str> {
    let data = vec![b'a'; 1_000_000];
    let mut digest = Sha256Blocks::default();
    let (chunks, remainder) = data.as_chunks::<32768>();
    for buf in chunks {
        digest.update(buf.as_chunks::<64>().0);
    }
    assert_eq!(
        hex(&digest.finish(remainder)),
        "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0"
    );
    for len in [0, 1, 55, 56, 63, 64, 65, 119, 120, 127, 128, 129] {
        let mut hash = Sha256Blocks::default();
        hash.update(&[[b'a'; 64]; 2]);
        let tail = data.get(..len).ok_or("fixture tail too short")?;
        let full = data.get(..128 + len).ok_or("fixture message too short")?;
        assert_eq!(hash.finish(tail), sha256(full));
    }
    Ok(())
}

#[test]
fn safe_tokens_and_scrubbing() {
    assert_eq!(Safe::new("d-core.v2").map(Safe::as_str), Ok("d-core.v2"));
    assert!(Safe::new("two\nlines").is_err());
    assert!(Safe::new("a/b").is_err());
    let mut bytes = [0x5a; 32];
    zeroize(&mut bytes);
    assert_eq!(bytes, [0; 32]);
    assert_eq!(ExitCode::from(Error::WriteFailed) as i32, 74);
    assert_eq!(ExitCode::from(Error::Unavailable) as i32, 75);
}
