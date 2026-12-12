//! Read-only inspection of the actual KitKat AAC and Opus provider libraries.
use std::path::Path;
#[path = "../../native/ev6_codec.rs"]
mod codec;

pub fn audit(role: &str, path: &Path) -> i32 {
    let Some(name) = codec::provider_name(role) else {
        return 2;
    };
    let live = [Path::new("/vendor/lib"), Path::new("/system/lib")]
        .iter()
        .any(|p| path == p.join(name));
    let data = match crate::read_regular(path, 8 << 20, live) {
        Ok(data) => data,
        Err(_) => return 20,
    };
    codec::audit_data(role, &data).err().unwrap_or(0)
}
