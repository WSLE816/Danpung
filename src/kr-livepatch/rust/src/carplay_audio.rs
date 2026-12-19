//! Compatibility adapter for pre-r5 manifests. The r5 package supplies the
//! assembler-produced feature directly to lp-native-porter.
#[path = "../../native/carplay_audio_formats.rs"]
mod formats;

pub fn apply(input: &[u8], delta: &[u8], stock: &str, output: &str, digest: &str) -> Result<Vec<u8>, String> {
    if stock != "2b748bf85652b683abfbc4ce55db3efa" || output != "7e71ad01f27f081dca7e9fb588ad9875"
        || digest != "29eda8f5b64d24fec9a2fa21159c234d3e1ed91777f5c1118ec60149ea0cd32f"
        || delta.len() != 354 || crate::md5(delta) != "0432f007b6acd5976a04d1247b29adb3" {
        return Err("unrecognized legacy audio recipe".into());
    }
    formats::apply_parts(input, include_bytes!("../../audio-formats/formats.bin"), None)
}
