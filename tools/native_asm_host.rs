// Isolated host adapter for the same verified function-slot rules used by lp-danpung.
// The Python owner supplies an ELF and assembled rules over stdin; this process never writes files.
#[path = "../src/kr-livepatch/native/assembly_slots.rs"]
mod core_slots;

use std::env;
use std::io::{self, Read, Write};

fn run() -> Result<(), String> {
    let mut args = env::args().skip(1);
    let mode = args.next().ok_or("missing operation")?;
    if args.next().is_some() {
        return Err("unexpected arguments".into());
    }
    let mut input = io::stdin().lock();
    let mut length = [0u8; 4];
    input.read_exact(&mut length).map_err(|e| e.to_string())?;
    let mut rule = Vec::new();
    let n = u32::from_le_bytes(length);
    input
        .by_ref()
        .take(u64::from(n))
        .read_to_end(&mut rule)
        .map_err(|e| e.to_string())?;
    if rule.len() != n as usize {
        return Err("truncated rule".into());
    }
    let mut image = Vec::new();
    input.read_to_end(&mut image).map_err(|e| e.to_string())?;
    let mut output = io::stdout().lock();
    match mode.as_str() {
        "locate" => {
            let (at, applied) = core_slots::locate(&image, &rule)?;
            writeln!(output, "{} {}", at, u8::from(applied)).map_err(|e| e.to_string())?;
        }
        "apply" => {
            core_slots::apply(&mut image, &rule, false)?;
            output.write_all(&image).map_err(|e| e.to_string())?;
        }
        _ => return Err("unknown operation".into()),
    }
    Ok(())
}

fn main() {
    if let Err(error) = run() {
        eprintln!("{}", error);
        std::process::exit(1);
    }
}
