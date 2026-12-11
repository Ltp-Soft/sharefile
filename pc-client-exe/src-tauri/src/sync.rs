use crate::config::VoidConfig;
use futures_util::StreamExt;
use reqwest::Client;
use serde::Deserialize;
use std::path::{Path, PathBuf};
use tokio::fs;
use tokio::io::AsyncWriteExt;

#[derive(Debug, Deserialize)]
struct PendingResponse {
    ok: bool,
    pending: Vec<PendingFile>,
}

#[derive(Debug, Deserialize)]
struct PendingFile {
    id: String,
    original_name: String,
    size_bytes: u64,
    download_url: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct AckResponse {
    ok: bool,
    purged_from_r2: bool,
    synced_pc_count: u64,
    active_pc_count: u64,
}

fn sanitize_filename(name: &str) -> String {
    let base = Path::new(name)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("void-file");
    let cleaned: String = base
        .chars()
        .map(|c| match c {
            '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*' => '_',
            c if c.is_control() => '_',
            c => c,
        })
        .collect();
    if cleaned.trim().is_empty() {
        "void-file".to_string()
    } else {
        cleaned
    }
}

fn unique_target_path(dir: &Path, file_name: &str) -> PathBuf {
    let candidate = dir.join(file_name);
    if !candidate.exists() {
        return candidate;
    }
    let stem = Path::new(file_name)
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("void-file");
    let ext = Path::new(file_name)
        .extension()
        .and_then(|s| s.to_str());

    for i in 1..1000 {
        let next_name = match ext {
            Some(e) => format!("{stem} ({i}).{e}"),
            None => format!("{stem} ({i})"),
        };
        let next_path = dir.join(next_name);
        if !next_path.exists() {
            return next_path;
        }
    }
    dir.join(format!("{}-{}", chrono::Utc::now().timestamp(), file_name))
}

/// Polls `/api/sync/pending`, streams each new file directly to disk in chunks,
/// renames atomically, and calls `/api/sync/ack`.
pub async fn sync_once(client: &Client, cfg: &VoidConfig) -> Result<Vec<String>, String> {
    let jwt = match cfg.jwt.as_deref() {
        Some(t) if !t.is_empty() => t,
        _ => return Ok(Vec::new()),
    };

    let sandbox = PathBuf::from(&cfg.sandbox_dir);
    fs::create_dir_all(&sandbox)
        .await
        .map_err(|e| format!("Cannot create sandbox folder {}: {e}", sandbox.display()))?;

    let base = cfg.server_url.trim_end_matches('/');
    let url = format!("{base}/api/sync/pending?device_id={}", cfg.device_id);
    let res = client
        .get(&url)
        .bearer_auth(jwt)
        .send()
        .await
        .map_err(|e| format!("Pending poll error: {e}"))?;

    if !res.status().is_success() {
        return Err(format!("Pending poll HTTP {}", res.status()));
    }

    let payload: PendingResponse = res
        .json()
        .await
        .map_err(|e| format!("Invalid pending JSON: {e}"))?;

    if !payload.ok || payload.pending.is_empty() {
        return Ok(Vec::new());
    }

    let mut logs = Vec::new();
    for item in payload.pending {
        let safe_name = sanitize_filename(&item.original_name);
        let final_path = unique_target_path(&sandbox, &safe_name);
        let part_path = sandbox.join(format!(".{}.voidpart", item.id));

        let dl_res = client
            .get(&item.download_url)
            .send()
            .await
            .map_err(|e| format!("Download failed for {}: {e}", item.original_name))?;

        if !dl_res.status().is_success() {
            logs.push(format!(
                "Skip {} (HTTP {})",
                item.original_name,
                dl_res.status()
            ));
            continue;
        }

        let mut out_file = fs::File::create(&part_path)
            .await
            .map_err(|e| format!("Cannot create temp file: {e}"))?;

        let mut stream = dl_res.bytes_stream();
        let mut download_err: Option<String> = None;
        while let Some(chunk_res) = stream.next().await {
            match chunk_res {
                Ok(chunk) => {
                    if let Err(e) = out_file.write_all(&chunk).await {
                        download_err = Some(format!("Write error: {e}"));
                        break;
                    }
                }
                Err(e) => {
                    download_err = Some(format!("Stream error: {e}"));
                    break;
                }
            }
        }

        if let Some(err_msg) = download_err {
            let _ = fs::remove_file(&part_path).await;
            logs.push(format!("Failed {}: {err_msg}", item.original_name));
            continue;
        }

        out_file
            .flush()
            .await
            .map_err(|e| format!("Flush failed: {e}"))?;
        drop(out_file);

        fs::rename(&part_path, &final_path)
            .await
            .map_err(|e| format!("Rename failed: {e}"))?;

        // Acknowledge sync receipt
        let ack_res = client
            .post(format!("{base}/api/sync/ack"))
            .bearer_auth(jwt)
            .json(&serde_json::json!({
                "fileId": item.id,
                "deviceId": cfg.device_id,
            }))
            .send()
            .await;

        match ack_res {
            Ok(r) if r.status().is_success() => {
                let ack: AckResponse = r.json().await.unwrap_or(AckResponse {
                    ok: true,
                    purged_from_r2: false,
                    synced_pc_count: 1,
                    active_pc_count: 1,
                });
                let suffix = if ack.purged_from_r2 {
                    " [Purged from R2]"
                } else {
                    ""
                };
                logs.push(format!(
                    "Synced {} ({} bytes, PC {}/{}){suffix}",
                    final_path.file_name().and_then(|s| s.to_str()).unwrap_or(&safe_name),
                    item.size_bytes,
                    ack.synced_pc_count,
                    ack.active_pc_count
                ));
            }
            Ok(r) => {
                logs.push(format!(
                    "Saved {}, ack HTTP {}",
                    safe_name,
                    r.status()
                ));
            }
            Err(e) => {
                logs.push(format!("Saved {}, ack error: {e}", safe_name));
            }
        }
    }

    Ok(logs)
}
