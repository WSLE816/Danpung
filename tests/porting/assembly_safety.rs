#[path = "../../src/kr-livepatch/native/assembly_slots.rs"]
mod slots;

const A: &str = "2:8:2:144b650bca8d7a3833fd1b6f9d94485f430f0e4f224ed01fd157f0c737d1168e:834f41685600d75656f5240ea6917557e44df2b4f1bff0ed9ee55c0daa81bb80:7a7a";
const B: &str = "2:8:2:f9d8ae74aed5fb62e6482a402f655a3a3f864d9f5826ad2b5557c48b3b4c0ad9:fa1787f046c965171dbdacdf8e18674a2e3ea91eac287f9882e1006288d77d55:7a7a";

fn image() -> Vec<u8> {
    let mut elf = vec![0; 512];
    elf[..7].copy_from_slice(b"\x7fELF\x01\x01\x01");
    for (at, v) in [
        (16, 3u16),
        (18, 40),
        (40, 52),
        (42, 32),
        (44, 1),
        (46, 40),
        (48, 3),
        (50, 2),
    ] {
        elf[at..at + 2].copy_from_slice(&v.to_le_bytes());
    }
    // One RX mapping, three sections (null, .text, .shstrtab).
    for (at, v) in [
        (20, 1u32),
        (28, 52),
        (32, 128),
        (36, 0x05000000),
        (52, 1),
        (68, 512),
        (72, 512),
        (76, 5),
        (168, 1),
        (172, 1),
        (176, 6),
        (180, 320),
        (184, 320),
        (188, 16),
        (212, 3),
        (224, 256),
        (228, 7),
    ] {
        elf[at..at + 4].copy_from_slice(&v.to_le_bytes());
    }
    elf[256..263].copy_from_slice(b"\0.text\0");
    elf[320..336].copy_from_slice(b"ABxxxxCDEFyyyyGH");
    elf
}

#[test]
fn both_slots_and_repeat() {
    let mut elf = image();
    assert_eq!(slots::locate(&elf, A.as_bytes()), Ok((320, false)));
    let rules = format!("{A},{B}");
    slots::apply(&mut elf, rules.as_bytes(), false).unwrap();
    assert_eq!(&elf[320..336], b"ABzzxxCDEFzzyyGH");
    let final_elf = elf.clone();
    slots::apply(&mut elf, rules.as_bytes(), false).unwrap();
    assert_eq!(elf, final_elf);
}

#[test]
fn later_failure_leaves_every_byte_unchanged() {
    let original = image();
    for rules in [
        format!("{A},{}", B.replace(":7a7a", ":7777")),
        format!("{A},{A}"),
        format!("{A},2:8:"),
    ] {
        let mut elf = original.clone();
        assert!(slots::apply(&mut elf, rules.as_bytes(), false).is_err());
        assert_eq!(elf, original);
    }
}

#[test]
fn damaged_headers_and_nonblank_install_input() {
    let original = image();
    for len in 0..original.len() {
        assert!(slots::locate(&original[..len], A.as_bytes()).is_err());
    }
    let mut elf = original.clone();
    assert!(slots::apply(&mut elf, A.as_bytes(), true).is_err());
    assert_eq!(original, elf);
}
