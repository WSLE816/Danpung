// Host regressions for the exact validator used by the statically linked vehicle porter.
#[path = "../../native/assembly_slots.rs"]
mod assembly_slots;
#[path = "../src/fragment_elf.rs"]
mod fragment_elf;

const SONAME: &[u8] = b"libProjectionDisplay.so";
const VA: usize = 0x1000;
const PH: usize = 52;
const DYNSTR: usize = 0x100;
const NAMES: usize = 0x130;
const DYNAMIC: usize = 0x170;
const REL: usize = 0x1c0;
const SECTIONS: usize = 0x500;
const WINDOW: &[u8] = &[0, 0xbf, 3, 0x20, 0x70, 0x47, 0, 0xbf];

fn word(buf: &mut [u8], at: usize, value: usize) {
    buf[at..at + 4].copy_from_slice(&(value as u32).to_le_bytes());
}

fn image(text: usize) -> Vec<u8> {
    let mut b = vec![0; 0x800];
    b[..7].copy_from_slice(b"\x7fELF\x01\x01\x01");
    for (at, value) in [
        (16, 3u16),
        (18, 40),
        (40, 52),
        (42, 32),
        (44, 2),
        (46, 40),
        (48, 4),
        (50, 2),
    ] {
        b[at..at + 2].copy_from_slice(&value.to_le_bytes());
    }
    let dynamic_len = 7 * 8;
    let names = b"\0.text\0.shstrtab\0.dynamic\0";
    for (at, value) in [
        (20, 1),
        (28, PH),
        (32, SECTIONS),
        (36, 0x05000000),
        // A single RX mapping for this synthetic shared library.
        (PH, 1),
        (PH + 8, VA),
        (PH + 16, 0x800),
        (PH + 20, 0x800),
        (PH + 24, 5),
        (PH + 28, 0x1000),
        (PH + 32, 2),
        (PH + 36, DYNAMIC),
        (PH + 40, VA + DYNAMIC),
        (PH + 48, dynamic_len),
        (PH + 52, dynamic_len),
        (PH + 56, 4),
        (SECTIONS + 40, 1),
        (SECTIONS + 44, 1),
        (SECTIONS + 48, 6),
        (SECTIONS + 52, VA + text),
        (SECTIONS + 56, text),
        (SECTIONS + 60, 48),
        (SECTIONS + 80, 7),
        (SECTIONS + 84, 3),
        (SECTIONS + 96, NAMES),
        (SECTIONS + 100, names.len()),
        (SECTIONS + 120, 17),
        (SECTIONS + 124, 6),
        (SECTIONS + 128, 2),
        (SECTIONS + 132, VA + DYNAMIC),
        (SECTIONS + 136, DYNAMIC),
        (SECTIONS + 140, dynamic_len),
    ] {
        word(&mut b, at, value);
    }
    b[DYNSTR + 1..DYNSTR + 1 + SONAME.len()].copy_from_slice(SONAME);
    b[NAMES..NAMES + names.len()].copy_from_slice(names);
    for (i, (tag, value)) in [
        (5, VA + DYNSTR),
        (10, SONAME.len() + 2),
        (14, 1),
        (17, VA + REL),
        (18, 8),
        (19, 8),
        (0, 0),
    ]
    .into_iter()
    .enumerate()
    {
        word(&mut b, DYNAMIC + i * 8, tag);
        word(&mut b, DYNAMIC + i * 8 + 4, value);
    }
    // A dynamic R_ARM_RELATIVE in a separate data location.
    word(&mut b, REL, VA + 0x340);
    word(&mut b, REL + 4, 23);
    b[text..text + 8].copy_from_slice(WINDOW);
    b
}

fn digest(data: &[u8]) -> String {
    assembly_slots::sha256(data)
        .iter()
        .map(|v| format!("{v:02x}"))
        .collect()
}

fn rule() -> Vec<u8> {
    let mut after = WINDOW.to_vec();
    after[2] = 4;
    format!("2:8:2:{}:{}:0420", digest(WINDOW), digest(&after)).into_bytes()
}

fn rejected(mut b: Vec<u8>, name: &[u8]) {
    let before = b.clone();
    assert!(fragment_elf::apply(&mut b, name, &rule()).is_err());
    assert_eq!(b, before);
}

#[test]
fn independently_moved_code_and_unrelated_changes_survive_repeat_application() {
    for text in [0x280, 0x300] {
        let mut current = image(text);
        current[0x400] = 0x31; // Pre-existing independent package data.
        let mut expected = current.clone();
        expected[text + 2] = 4;
        fragment_elf::apply(&mut current, SONAME, &rule()).unwrap();
        assert_eq!(current, expected);
        fragment_elf::apply(&mut current, SONAME, &rule()).unwrap();
        assert_eq!(current, expected);
    }
}

#[test]
fn corrupted_identity_or_missing_loader_table_is_rejected() {
    let original = image(0x280);
    rejected(original.clone(), b"libProjectionOther.so");
    for (field, value) in [
        (PH + 32, 0),            // Valid-looking SHT_DYNAMIC alone is insufficient.
        (PH + 36, DYNAMIC + 8),  // File offset must match the mapped dynamic VA.
        (DYNAMIC + 16, 5),       // Repeated STRTAB, missing SONAME.
        (DYNAMIC + 20, 0x10000), // SONAME outside DT_STRSZ.
        (DYNAMIC + 48, 1),       // Missing DT_NULL terminator.
        (DYNAMIC + 24, 36),      // Packed relocations require a different parser.
        (SECTIONS + 96, 0x280),  // Section name table is aliased to code.
    ] {
        let mut damaged = original.clone();
        word(&mut damaged, field, value);
        rejected(damaged, SONAME);
    }
}

#[test]
fn overlapping_relocations_or_nonunique_windows_preserve_every_byte() {
    let text = 0x280;
    for (target, kind) in [
        (VA + text + 2, 23),
        (VA + text, 23),
        (VA + text - 3, 13),
        (VA + 0x340, 20),
    ] {
        let mut current = image(text);
        word(&mut current, REL, target);
        word(&mut current, REL + 4, kind);
        rejected(current.clone(), SONAME);
        current[text + 2] = 4; // An already edited slot is subject to the same loader checks.
        rejected(current, SONAME);
    }
    let mut duplicate = image(text);
    duplicate[text + 16..text + 24].copy_from_slice(WINDOW);
    rejected(duplicate, SONAME);
}
