use crate::config::VoidConfig;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use std::path::Path;
use tokio::fs::File;
use tokio::io::AsyncReadExt;

const CHUNK_SIZE: usize = 10 * 1024 * 1024; // 10MB chunks

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MultipartInitResponse {
    ok: bool,
    file_id: String,
    r2_key: String,
    upload_id: String,
    part_size: usize,
    parts: Vec<PartTarget>,
    error: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PartTarget {
    part_number: usize,
    url: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct CompletedPart {
    part_number: usize,
    etag: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct CompletePayload {
    file_id: String,
    r2_key: String,
    upload_id: String,
    file_name: String,
    size_bytes: u64,
    mime_type: String,
    parts: Vec<CompletedPart>,
}

#[derive(Debug, Deserialize)]
struct PartUploadJson {
    etag: Option<String>,
}

/// Streams a local file to R2 in 10MB chunks without loading the whole file into RAM.
pub async fn upload_file_multipart(
    client: &Client,
    cfg: &VoidConfig,
    file_path: &Path,
) -> Result<String, String> {
    let jwt = cfg
        .jwt
        .as_deref()
        .ok_or_else(|| "Device is not registered (missing JWT)".to_string())?;

    if !file_path.exists() {
        return Err(format!("File not found: {}", file_path.display()));
    }

    let meta = tokio::fs::metadata(file_path)
        .await
        .map_err(|e| format!("Cannot read metadata: {e}"))?;
    let size_bytes = meta.len();
    let file_name = file_path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("upload.bin")
        .to_string();
    let mime_type = mime_guess::from_path(file_path)
        .first_or_octet_stream()
        .essence_str()
        .to_string();

    let part_count = ((size_bytes.max(1) + CHUNK_SIZE as u64 - 1) / CHUNK_SIZE as u64) as usize;
    let base = cfg.server_url.trim_end_matches('/');

    let init_res = client
        .post(format!("{base}/api/upload/multipart/init"))
        .bearer_auth(jwt)
        .json(&serde_json::json!({
            "fileName": file_name,
            "sizeBytes": size_bytes,
            "mimeType": mime_type,
            "partSize": CHUNK_SIZE,
            "partCount": part_count,
        }))
        .send()
        .await
        .map_err(|e| format!("Init request failed: {e}"))?;

    if !init_res.status().is_success() {
        let status = init_res.status();
        let body = init_res.text().await.unwrap_or_default();
        return Err(format!("Init failed ({status}): {body}"));
    }

    let init_data: MultipartInitResponse = init_res
        .json()
        .await
        .map_err(|e| format!("Invalid init response: {e}"))?;

    if !init_data.ok {
        return Err(init_data.error.unwrap_or_else(|| "Multipart init rejected".into()));
    }

    let mut file = File::open(file_path)
        .await
        .map_err(|e| format!("Cannot open file: {e}"))?;

    let effective_part_size = init_data.part_size.max(5 * 1024 * 1024);
    let mut buffer = vec![0u8; effective_part_size];
    let mut completed_parts = Vec::with_capacity(init_data.parts.length_or_zero());

    for part in &init_data.parts {
        let mut filled = 0usize;
        while filled < effective_part_size {
            let n = file
                .read(&mut buffer[filled..])
                .await
                .map_err(|e| format!("Read error: {e}"))?;
            if n == 0 {
                break;
            }
            filled += n;
        }

        // Allow empty 0-byte file single part
        let slice = if filled == 0 && part.part_number == 1 && size_bytes == 0 {
            Vec::new()
        } else if filled == 0 {
            break;
        } else {
            buffer[..filled].to_vec()
        };

        let put_res = client
            .put(&part.url)
            .body(slice)
            .send()
            .await
            .map_err(|e| format!("Part {} upload failed: {e}", part.part_number))?;

        if !put_res.status().is_success() {
            let st = put_res.status();
            let err_txt = put_res.text().await.unwrap_or_default();
            return Err(format!("Part {} rejected ({st}): {err_txt}", part.part_number));
        }

        let header_etag = put_res
            .headers()
            .get("etag")
            .and_then(|v| v.to_str().ok())
            .map(|s| s.trim_matches('"').to_string());

        let etag = match header_etag {
            Some(e) if !e.is_empty() => e,
            _ => {
                let json: PartUploadJson = put_res
                    .json()
                    .await
                    .map_err(|e| format!("Missing ETag on part {}: {e}", part.part_number))?;
                json.etag
                    .unwrap_or_default()
                    .trim_matches('"')
                    .to_string()
            }
        };

        completed_parts.push(CompletedPart {
            part_number: part.part_number,
            etag,
        });
    }

    let complete_res = client
        .post(format!("{base}/api/upload/multipart/complete"))
        .bearer_auth(jwt)
        .json(&CompletePayload {
            file_id: init_data.file_id.clone(),
            r2_key: init_data.r2_key,
            upload_id: init_data.upload_id,
            file_name: file_name.clone(),
            size_bytes,
            mime_type,
            parts: completed_parts,
        })
        .send()
        .await
        .map_err(|e| format!("Complete request failed: {e}"))?;

    if !complete_res.status().is_success() {
        let st = complete_res.status();
        let body = complete_res.text().await.unwrap_or_default();
        return Err(format!("Complete failed ({st}): {body}"));
    }

    Ok(format!("Uploaded {file_name} ({size_bytes} bytes)"))
}

trait LenHelper {
    fn length_or_zero(&self) -> usize;
}
impl<T> LenHelper for Vec<T> {
    fn length_or_zero(&self) -> usize {
        self.len()
    }
}
