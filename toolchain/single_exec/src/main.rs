// SPDX-License-Identifier: GPL-3.0-or-later
//! Stock-only single-exec evaluation. No writes to NEMESIS, its queue or its caches.
#![cfg_attr(not(test), deny(
    clippy::print_stdout, clippy::print_stderr, clippy::unwrap_used, clippy::expect_used,
    clippy::panic, clippy::unreachable, clippy::todo, clippy::unimplemented,
    unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks,
))]
mod catalog;
#[path = "../../../src/kr-livepatch/rust/src/delta.rs"]
mod delta;
#[cfg(not(feature = "replay"))]
#[path = "../../../src/kr-livepatch/rust/src/odex.rs"]
mod odex;
mod port;
#[allow(dead_code)]
#[path = "../../../src/kr-livepatch/native/assembly_slots.rs"]
mod slots;

use catalog::{Catalog, Route};
use std::{
    env, fs,
    io::{Read, Write},
    os::unix::fs::OpenOptionsExt,
    path::Path,
};
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const MAX: usize = delta::MAX_OUT;
const PIN: &str = "070c584d08d49a733976c09db9290ee2680fa1a4df977e2a2d255de6aadc44d3";
fn hex(data: &[u8]) -> String {
    data.iter().map(|b| format!("{b:02x}")).collect()
}
fn md5(data: &[u8]) -> String {
    format!("{:x}", md5::compute(data))
}
fn digest(data: &[u8]) -> String {
    hex(&slots::sha256(data))
}
fn read_regular(path: &Path, max: usize, _follow: bool) -> std::io::Result<Vec<u8>> {
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.len() == 0 || meta.len() > max as u64 {
        return Err(std::io::Error::other("invalid file"));
    }
    let mut bytes = Vec::with_capacity(meta.len() as usize);
    file.take(max as u64 + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 != meta.len() {
        return Err(std::io::Error::other("input changed"));
    }
    Ok(bytes)
}
fn read(path: &Path) -> Result<Vec<u8>> {
    Ok(read_regular(path, 32 << 20, false)?)
}
fn publish(path: &Path, bytes: &[u8]) -> std::result::Result<(), String> {
    let tmp = path.with_extension(format!("danpung-tmp-{}", std::process::id()));
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&tmp)
        .map_err(|e| e.to_string())?;
    let result = (|| -> Result<()> {
        file.write_all(bytes)?;
        file.sync_all()?;
        drop(file);
        if read(&tmp)? != bytes {
            return Err("output verification failed".into());
        }
        fs::rename(&tmp, path)?;
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result.map_err(|e| e.to_string())
}

#[cfg(not(feature = "replay"))]
fn identity() -> Result<(String, String)> {
    use std::process::Command;
    let product = Command::new("/system/bin/getprop")
        .arg("ro.build.product")
        .output()?;
    let state = Command::new("bin/DCore")
        .args(["ctl", "ui-state"])
        .output()?;
    if !state.status.success() || !product.status.success() {
        return Err("DCore unavailable".into());
    }
    let product = std::str::from_utf8(&product.stdout)?.trim();
    let parts: Vec<_> = product.split('.').collect();
    let [_, "KOR", _, gen @ ("V039" | "V040"), _, _] = parts.as_slice() else {
        return Err("unsupported firmware".into());
    };
    let text = std::str::from_utf8(&state.stdout)?;
    let field = |key: &str| {
        let mut values = text.lines().filter_map(|s| s.strip_prefix(key));
        values.next().filter(|_| values.next().is_none())
    };
    let model = field("onebin_model=").ok_or("unknown model")?;
    if !model.ends_with("_kr") {
        return Err("no active model".into());
    }
    let key = match field("compat_tier=") {
        Some("verified") => format!(
            "{}{}",
            model.trim_end_matches("_kr"),
            if *gen == "V040" { "040" } else { "" }
        ),
        Some("compat") => "compat".to_owned(),
        _ => return Err("DCore did not admit this build".into()),
    };
    Ok((gen.to_string(), key))
}

fn restore(
    c: &Catalog<'_>,
    system: &Path,
    gen: &str,
    key: &str,
    app: &str,
    input: &Path,
    output: &Path,
) -> Result<()> {
    let source = read(input)?;
    let (route, dex) = match c.route(system, gen, key, app, &source)? {
        Route::Fast { path, target } => {
            let patch = c.member(&path)?;
            let output_md5 = hex(patch.get(28..44).ok_or("truncated LPD1")?);
            let dex = delta::apply(&source, &patch, &md5(&source), &output_md5)?;
            if digest(&dex) != target {
                return Err("wrong approved DEX".into());
            }
            ("fast", dex)
        }
        Route::Port => ("port", port::rebuild(c, system, gen, app, &source)?),
    };
    port::check_dex(&dex)?;
    #[cfg(feature = "replay")]
    publish(output, &dex)?;
    #[cfg(not(feature = "replay"))]
    odex::install(&dex, output)?;
    let _ = writeln!(std::io::stderr().lock(),
        "single-exec app={app} gen={gen} route={route} dex={}",
        digest(&dex)
    );
    Ok(())
}
fn run() -> Result<()> {
    let bytes = read(Path::new("catalog.tsv"))?;
    if digest(&bytes) != PIN {
        return Err("wrong catalog".into());
    }
    let c = Catalog::parse(std::str::from_utf8(&bytes)?)?;
    let args = env::args_os()
        .skip(1)
        .map(|arg| arg.into_string().map_err(|_| "invalid argument encoding".into()))
        .collect::<Result<Vec<_>>>()?;
    match args
        .iter()
        .map(String::as_str)
        .collect::<Vec<_>>()
        .as_slice()
    {
        ["verify"] => c.verify_all(),
        #[cfg(feature = "replay")]
        ["replay", root, gen, key, app, input, output]
            if input != output && !Path::new(output).exists() =>
        {
            restore(
                &c,
                Path::new(root),
                gen,
                key,
                app,
                Path::new(input),
                Path::new(output),
            )
        }
        #[cfg(not(feature = "replay"))]
        ["odex", app, input, output] if input != output => {
            let (gen, key) = identity()?;
            restore(
                &c,
                Path::new("/system"),
                &gen,
                &key,
                app,
                Path::new(input),
                Path::new(output),
            )
        }
        _ => Err("invalid exec invocation".into()),
    }
}
fn main() {
    if let Err(e) = run() {
        let _ = writeln!(std::io::stderr().lock(), "single-exec stopped: {e}");
        std::process::exit(1)
    }
}
