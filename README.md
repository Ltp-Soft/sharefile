# Void Dropzone — Personal Zero-Storage Cloud Relay

Hệ sinh thái truyền tải & đồng bộ tệp đa thiết bị không lưu tạm trên điện thoại (**Personal Void Dropzone Ecosystem**), gồm 4 thành phần:

1. **`cloudflare-backend/` (`void-dropzone-api`)**: Hono API trên Cloudflare Workers + R2 Object Storage (`void-dropzone-files`, 7-day lifecycle expiration + daily Cron) + SQLite (`VoidDb` Durable Object SQLite + `schema.sql` tương thích D1). Hỗ trợ Multipart 10MB chunks, HTTP `Range` (`206 Partial Content`) 1h Signed URLs, WebSocket `/api/events`, và **Smart Cleanup** (chỉ xóa tệp khỏi R2 khi toàn bộ Active PCs đã xác nhận tải về).
2. **`web-portal/` (`void-dropzone-web`)**: Giao diện Web Portal + Feed Cloud + Media Streamer không tải về + **60FPS 32-Frame Witch Rift Canvas Overlay** (`witch_rift_spritesheet.png` alpha-keyed) + trang tải `/downloads`.
3. **`pc-client-exe/` (`VoidSync-Setup.exe`)**: Ứng dụng Windows System Tray (Tauri v2 + Rust) tự đồng bộ mỗi 15s về thư mục Sandbox (`D:\VoidDropzone`), stream disk không tốn RAM, và tích hợp menu chuột phải Explorer **"Send to Void Dropzone"** (`HKCU\Software\Classes\*\shell\VoidDropzone`).
4. **`android-app/` (`VoidDrop.apk`)**: Ứng dụng Kotlin + Jetpack Compose với Floating Dropzone Orb (`SYSTEM_ALERT_WINDOW`), Zero-Storage Screenshot Snip & Live H.264 Stream Recorder (`MediaProjection`), Chat Link Interceptor (`NotificationListenerService` cho Zalo/Messenger/Telegram), và **60FPS 32-Frame Dimensional Rift & Witch Hand** (`RiftSpriteOverlay.kt`).

---

## Live Endpoints (`ltp-soft.com`)
- **Web Portal & Same-Origin API:** `https://void.ltp-soft.com` (alias: `https://share.ltp-soft.com`)
- **Downloads Hub:** `https://void.ltp-soft.com/downloads`
- **Direct API Origin:** `https://void-api.ltp-soft.com` / `https://void-dropzone-api.loc-gvn1.workers.dev`

> **Default Initial Access PIN (`ACCESS_SECRET`):** `VOID-2026` (bạn có thể đổi bất cứ lúc nào bằng `wrangler secret put ACCESS_SECRET`).

---

## GitHub Actions & Tự động Build Client
- `.github/workflows/build-exe.yml`: Tự động biên dịch `VoidSync-Setup.exe` trên `windows-latest` và đính kèm vào GitHub Release `latest`.
- `.github/workflows/build-apk.yml`: Tự động biên dịch `VoidDrop.apk` trên `ubuntu-latest` và đính kèm vào GitHub Release `latest`.

## Phát triển Cục bộ (Local Dev)
```powershell
# Backend Worker
cd cloudflare-backend
npm install
npm run dev

# Web Portal
cd web-portal
npm install
npm run dev
```
