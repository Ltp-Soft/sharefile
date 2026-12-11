# PROJECT MASTER SPECIFICATION: PERSONAL VOID DROPZONE ECOSYSTEM

## 1. SYSTEM VISION & ARCHITECTURE
A private, multi-device, zero-storage file transfer & capture ecosystem ("Void Dropzone") built across 3 pillars:
1. **Cloud Relay & State Engine (Cloudflare):** R2 Object Storage (ephemeral zero-egress file vault) + D1 SQLite Database (multi-PC sync state tracking) + Hono Worker API (S3 Multipart Presigned URLs).
2. **Multi-PC Sync Client (`VoidSync.exe`):** Lightweight Windows desktop tray application (Tauri/Rust or Go) installed on both Home PC and Office PC. Automatically downloads new files to local sandbox folders, tracks per-device sync state, and supports Windows Explorer right-click "Send to Void".
3. **Android Native Power App (`VoidDrop.apk` - Kotlin):** System-level Android app featuring a **Floating Dropzone Bubble** (`SYSTEM_ALERT_WINDOW`), instant zero-storage Screenshot & Screen-Stream Recorder (`MediaProjection`), auto-link/notification interceptor, and a **60FPS 32-Frame 2D Game Sprite Sheet Animation** ("Dimensional Rift & Witch Hand") when ingesting files.

---

## 2. PILLAR 1: CLOUDFLARE BACKEND (R2 + D1 + WORKERS)

### A. Multi-PC Sync State Logic (Cloudflare D1)
To support multiple PCs (`PC-OFFICE`, `PC-HOME`) without one PC deleting files before the other downloads them:
* **`devices` table:** `id (TEXT PK)`, `name (TEXT)`, `last_seen (INTEGER)`, `is_active (BOOLEAN)`.
* **`files` table:** `id (TEXT PK)`, `r2_key (TEXT)`, `original_name (TEXT)`, `size_bytes (INTEGER)`, `mime_type (TEXT)`, `origin_device (TEXT)`, `created_at (INTEGER)`, `expires_at (INTEGER)`.
* **`sync_receipts` table:** `file_id (TEXT)`, `device_id (TEXT)`, `synced_at (INTEGER)`, `PRIMARY KEY (file_id, device_id)`.
* **Smart Cleanup Rule:** A file is deleted from R2 immediately ONLY when `COUNT(sync_receipts for file_id) >= COUNT(active PCs)`, OR automatically purged after `7 days` via R2 Lifecycle Rules.

### B. Worker API Endpoints (Hono)
* `POST /api/auth/register-device`: Registers a PC or Android device using `ACCESS_SECRET` PIN and returns a device-specific JWT.
* `POST /api/upload/multipart/init`: Returns `uploadId` and S3 Presigned Part URLs (10MB chunks) so Android/PC uploads multi-GB files directly to R2 without hitting the 100MB Worker limit.
* `POST /api/upload/multipart/complete`: Finalizes R2 object and inserts metadata into D1 `files`.
* `GET /api/sync/pending`: Called by PC `.exe` daemons; returns files where `file_id` is NOT in `sync_receipts` for the requesting `device_id`.
* `POST /api/sync/ack`: Marks a file as downloaded for that specific PC and triggers R2 deletion if all registered PCs have synced it.
* `GET /api/files/:id/stream`: Generates a 1-hour Signed GET URL supporting HTTP `Range` headers for zero-download media playback.

---

## 3. PILLAR 2: MULTI-PC CLIENT (`VoidSync.exe`)
* **Tech Stack:** Tauri (Rust backend + lightweight HTML/JS settings UI) compiled via GitHub Actions into a single Windows installer/executable (`VoidSync-Setup.exe`) hosted directly on the user's Cloudflare Pages website (`/downloads`).
* **Core Features:**
  * **System Tray & Auto-Start:** Runs silently in Windows System Tray on boot.
  * **Per-PC Sandbox Folder:** User configures local folder (e.g., `D:\VoidDropzone`). Polls `/api/sync/pending` every 15s (or listens via WebSocket/SSE) and streams files straight to disk via chunked HTTP streams (zero RAM spike).
  * **Windows Explorer Context Menu:** Registers `"Send to Void Dropzone"` in Windows Registry (`HKEY_CLASSES_ROOT\*\shell\VoidDropzone`) for instant 1-click upload from Office PC to Home PC/Phone.

---

## 4. PILLAR 3: ANDROID NATIVE POWER APP (`VoidDrop.apk`)
* **Tech Stack:** Kotlin + Jetpack Compose + Hardware-Accelerated Android `Canvas` Sprite Renderer + OkHttp3 (Multipart streaming).
* **Required System Permissions:**
  * `SYSTEM_ALERT_WINDOW` (Floating Bubble & Dimensional Rift Overlay)
  * `FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_MEDIA_PROJECTION` (Zero-storage screen capture & live chunked screen recording)
  * `BIND_NOTIFICATION_LISTENER_SERVICE` (Auto-intercept links/files from Zalo/Telegram notifications)
  * `RECEIVE_BOOT_COMPLETED` (Auto-start floating service)

### Feature Module 1: Floating Dropzone Bubble & Cross-App Ingestion
1. **Persistent Edge-Docked Orb:** A sleek purple-black arcane orb docked cleanly on the screen edge (auto-dims when idle).
2. **Drag-and-Drop / Share Target / Clipboard Intercept:**
   * Dragging text/links/images onto the expanded drop target OR tapping the orb triggers immediate upload to R2.
   * Registers native Android `ACTION_SEND` & `ACTION_SEND_MULTIPLE` intents so sharing from Zalo/Messenger bypasses local gallery storage and triggers the Rift Sprite Animation directly.
3. **Zero-Storage Instant Snip & Screen Recorder (`MediaProjection`):**
   * **Double-Tap Orb (Snip):** Captures current screen (or user-drawn crop box) into a memory `Bitmap` -> compresses to WebP -> uploads straight to R2 -> recycles `Bitmap` immediately (0 bytes saved to phone storage).
   * **Long-Press Orb (Stream Record):** Captures screen video via `MediaCodec` (H.264) in 5MB memory ring-buffers and uploads chunks live to R2 Multipart Upload. When stopped, R2 assembles the complete `.mp4` for the PCs without ever writing to the phone's flash storage.

### Feature Module 2: Auto-Intercept Zalo/Messenger Links (`NotificationListenerService`)
* Monitors incoming notifications from user-selected packages (`com.zing.zalo`, `com.facebook.orca`, `org.telegram.messenger`).
* Extracts URLs, tracking codes, or shared document metadata using regex and silently pushes them as `.url` / `.txt` notes to R2/D1 so they appear immediately on the PC.

---

## 5. 60FPS 2D SPRITE SHEET ANIMATION: "DIMENSIONAL RIFT & WITCH HAND"
The user has provided a pre-rendered 32-frame 2D game sprite sheet asset stored in `android-app/app/src/main/assets/witch_rift_spritesheet.png`.

### A. Sprite Sheet Specifications & Grid Layout
* **Asset Location:** `app/src/main/assets/witch_rift_spritesheet.png` (loaded with `BitmapFactory.Options().apply { inScaled = false }` to preserve crisp artwork).
* **Grid Dimensions:** **8 Columns × 4 Rows = 32 Total Frames** (indexed `0` to `31`, left-to-right, top-to-bottom).
  * `frameWidth = sheetWidth / 8`
  * `frameHeight = sheetHeight / 4`
  * `col = frameIndex % 8`
  * `row = frameIndex / 8`
* **Frame Breakdown (32-Frame Choreography):**
  * **Frames 0–7 (Row 1):** Purple cosmic spark ignites and tears open a jagged 8-point dimensional portal surrounded by floating dark rocks and glowing alchemy runes.
  * **Frames 8–15 (Row 2):** Slender pale witch hand (black lace cuff, golden wrist runes, silver gemstone rings, dark-violet claws) emerges from the portal and reaches toward a compact yellow chat-style folder icon.
  * **Frames 16–23 (Row 3):** Claws delicately pinch and grasp the compact folder icon; purple lightning crackles around the folder as the portal swirls into a vortex.
  * **Frames 24–31 (Row 4):** Witch hand pulls the folder completely inside the swirling cosmic vortex; the portal collapses inward and dissipates into glowing embers.

### B. Black Background Removal & Screen Overlay Alignment
1. **Pure Black (`#000000`) Transparency Conversion (Critical):**
   * Since the sprite sheet has a solid black background, convert it on load (once into an in-memory `Bitmap` cache) OR render using hardware-accelerated `PorterDuff.Mode.SCREEN` / `BlendMode.Screen` on a hardware layer (`View.setLayerType(View.LAYER_TYPE_HARDWARE, null)`).
   * *Recommended Pixel-Alpha Pre-processor on App Startup (Background Thread):* Compute `alpha = max(R, G, B)` for dark pixels (`luminance < 35`) with smooth falloff so the black background becomes 100% transparent (`ARGB_8888`), allowing the witch hand and compact folder icon to remain opaque while the purple/cyan lightning glows cleanly over bright white Zalo/Messenger chat screens!
   * *Watermark Cleanup:* Crop/mask out the bottom-right 4-point star watermark in `Frame 31` (`col = 7, row = 3`) during pre-processing so Frame 31 ends completely transparent.
2. **Spatial Positioning & Scale on Mobile Screen:**
   * When triggered from the Floating Bubble or Share Sheet, display a fullscreen `WindowManager` overlay (`TYPE_APPLICATION_OVERLAY`, `FLAG_NOT_TOUCHABLE or FLAG_LAYOUT_IN_SCREEN`).
   * Scale the sprite cell to `~280dp – 340dp` wide and position it so the **folder icon contact point (Frames 14–19)** aligns directly over the Floating Bubble's current `(x, y)` screen coordinates (or screen center if triggered via Share Intent).
   * **Playback Timing:** Run via `ValueAnimator.ofInt(0, 31)` with `LinearInterpolator` over `1100ms` (~28–30 FPS source frames interpolated smoothly on 60Hz/120Hz displays) or `600ms` for snappy 60FPS playback. Automatically remove the overlay view in `onAnimationEnd`.

---

## 6. DIRECTORY STRUCTURE FOR ANTIGRAVITY

```
/
├── SPEC.md
├── wrangler.toml                          # Cloudflare Worker, R2 & D1 bindings
├── cloudflare-backend/                    # Hono API + D1 Schema + R2 Presigner
│   ├── schema.sql                         # D1 tables (devices, files, sync_receipts)
│   └── src/
│       ├── index.ts
│       ├── r2.ts
│       └── sync.ts
├── web-portal/                            # Cloudflare Pages (My Documents Feed + .exe Download Hub)
│   └── src/
├── pc-client-exe/                         # Tauri (Rust + Web) Windows Tray App
│   ├── src-tauri/
│   │   ├── src/main.rs                    # Polling daemon, chunked downloader, Explorer context menu
│   │   └── tauri.conf.json
│   └── .github/workflows/build-exe.yml      # Auto-builds VoidSync-Setup.exe on push
└── android-app/                           # Native Kotlin Android App
    └── app/src/main/
        ├── AndroidManifest.xml            # Overlay, MediaProjection, NotificationListener, ShareTarget
        ├── assets/
        │   └── witch_rift_spritesheet.png # 8x4 (32-frame) sprite sheet asset
        └── java/com/voiddrop/app/
            ├── service/
            │   ├── FloatingVoidService.kt       # Edge orb + Drag/Drop target
            │   ├── RiftSpriteOverlay.kt         # 8x4 Sprite Sheet player + Alpha keyer
            │   ├── ZeroStorageCaptureService.kt # MediaProjection Snip & Live R2 Streamer
            │   └── ChatLinkInterceptor.kt       # NotificationListenerService
            ├── network/
            │   └── R2MultipartUploader.kt       # Streaming chunked uploader
            └── ui/
                └── MainActivity.kt              # Cloud feed, media streamer, permissions setup
```

## 7. EXECUTION ORDER FOR ANTIGRAVITY
1. **Step 1:** Generate `cloudflare-backend` (D1 `schema.sql`, R2 S3 Presigned Multipart endpoints, device sync endpoints) and `wrangler.toml`.
2. **Step 2:** Generate `web-portal` (Cloud feed viewer with video streaming + download page for `.exe` and `.apk`).
3. **Step 3:** Generate `pc-client-exe` (Tauri Rust background sync service + Windows right-click registry installer + GitHub Actions workflow to compile `.exe`).
4. **Step 4:** Generate `android-app` (Kotlin project with `FloatingVoidService`, `ZeroStorageCaptureService`, `ChatLinkInterceptor`, and `RiftSpriteOverlay.kt` configured to load `assets/witch_rift_spritesheet.png` as an 8×4 32-frame sprite sheet with black-background alpha keying).