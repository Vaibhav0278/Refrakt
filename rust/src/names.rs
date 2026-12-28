//! How file names cross into Java. Linux names are arbitrary bytes; Java
//! strings are not. Valid UTF-8 passes unchanged. Each other byte (always 0x80
//! or above) becomes one private-use character, U+10FF80 to U+10FFFF, so the
//! exact bytes can be recovered. A name that really contains one of those
//! characters has its bytes escaped too, which keeps the mapping reversible.
//! Escapes can never produce "/", NUL or ".".

use std::ffi::{OsStr, OsString};
use std::os::unix::ffi::{OsStrExt, OsStringExt};
use std::path::{Path, PathBuf};

const BASE: u32 = 0x10FF00;

fn escape(byte: u8) -> char {
    char::from_u32(BASE + u32::from(byte)).expect("private-use code point")
}

pub fn encode(name: impl AsRef<OsStr>) -> String {
    let mut out = String::new();
    for chunk in name.as_ref().as_bytes().utf8_chunks() {
        for c in chunk.valid().chars() {
            if u32::from(c) >= BASE + 0x80 {
                let mut utf8 = [0; 4];
                out.extend(c.encode_utf8(&mut utf8).bytes().map(escape));
            } else {
                out.push(c);
            }
        }
        out.extend(chunk.invalid().iter().map(|&b| escape(b)));
    }
    out
}

pub fn decode(text: &str) -> OsString {
    let mut out = Vec::with_capacity(text.len());
    for c in text.chars() {
        if u32::from(c) >= BASE + 0x80 {
            out.push((u32::from(c) - BASE) as u8);
        } else {
            out.extend(c.encode_utf8(&mut [0; 4]).bytes());
        }
    }
    OsString::from_vec(out)
}

pub fn path(text: &str) -> PathBuf {
    PathBuf::from(decode(text))
}

pub fn encode_path(path: &Path) -> String {
    encode(path.as_os_str())
}
