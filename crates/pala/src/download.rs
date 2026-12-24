//! Download repository indexes and packages over HTTPS.

use std::io::Read;
use std::time::Duration;

use crate::repo;

#[derive(Clone, Debug)]
pub struct DownloadError(pub String);

impl std::fmt::Display for DownloadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "download error: {}", self.0)
    }
}

impl std::error::Error for DownloadError {}

/// Fetch a URL into memory.
pub fn get(url: &str) -> Result<Vec<u8>, DownloadError> {
    let agent = ureq::Agent::config_builder()
        .timeout_global(Some(Duration::from_secs(120)))
        .build()
        .new_agent();
    let mut response = agent
        .get(url)
        .call()
        .map_err(|e| DownloadError(e.to_string()))?;
    let mut body = Vec::new();
    response
        .body_mut()
        .as_reader()
        .read_to_end(&mut body)
        .map_err(|e| DownloadError(e.to_string()))?;
    Ok(body)
}

/// Fetch a URL and verify its SHA-256 against `expected`.
pub fn get_verified(url: &str, expected_sha256: &str) -> Result<Vec<u8>, DownloadError> {
    let body = get(url)?;
    let actual = repo::sha256(&body);
    if actual != expected_sha256 {
        return Err(DownloadError(format!(
            "checksum mismatch for {url}: expected {expected_sha256}, got {actual}"
        )));
    }
    Ok(body)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn verifies_sha256() {
        let bytes = b"hello";
        let hash = repo::sha256(bytes);
        assert_eq!(
            hash,
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
        );
        assert!(get_verified("http://127.0.0.1:1/never", "x").is_err());
    }
}
