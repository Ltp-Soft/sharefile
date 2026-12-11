#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod config;
mod registry;
mod sync;
mod uploader;

use config::{load_config, save_config, VoidConfig};
use reqwest::Client;
use serde::Deserialize;
use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::Arc;
use tauri::menu::{MenuBuilder, MenuItemBuilder};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Emitter, Manager, State, WindowEvent};
use tauri_plugin_dialog::DialogExt;
use tauri_plugin_notification::NotificationExt;
use tokio::sync::Mutex;

#[derive(Clone)]
struct AppState {
    config: Arc<Mutex<VoidConfig>>,
    logs: Arc<Mutex<VecDeque<String>>>,
    client: Client,
}

impl AppState {
    async fn push_log(&self, line: String) {
        let entry = format!("[{}] {line}", chrono::Local::now().format("%H:%M:%S"));
        let mut guard = self.logs.lock().await;
        guard.push_front(entry);
        while guard.len() > 100 {
            guard.pop_back();
        }
    }
}

#[derive(Debug, Deserialize)]
struct RegisterResp {
    ok: bool,
    token: Option<String>,
    error: Option<String>,
}

#[tauri::command]
async fn get_config(state: State<'_, AppState>) -> Result<VoidConfig, String> {
    Ok(state.config.lock().await.clone())
}

#[tauri::command]
async fn get_sync_logs(state: State<'_, AppState>) -> Result<Vec<String>, String> {
    let guard = state.logs.lock().await;
    Ok(guard.iter().cloned().collect())
}

#[tauri::command]
async fn save_settings(
    state: State<'_, AppState>,
    server_url: String,
    device_name: String,
    sandbox_dir: String,
    poll_interval_secs: u64,
) -> Result<VoidConfig, String> {
    let mut cfg = state.config.lock().await;
    cfg.server_url = server_url.trim().trim_end_matches('/').to_string();
    cfg.device_name = device_name.trim().to_string();
    cfg.sandbox_dir = sandbox_dir.trim().to_string();
    cfg.poll_interval_secs = poll_interval_secs.max(5);
    save_config(&cfg)?;
    let cloned = cfg.clone();
    drop(cfg);
    state
        .push_log(format!("Saved config (sandbox: {})", cloned.sandbox_dir))
        .await;
    Ok(cloned)
}

#[tauri::command]
async fn register_device(
    state: State<'_, AppState>,
    server_url: String,
    pin: String,
    device_id: String,
    device_name: String,
) -> Result<VoidConfig, String> {
    let base = server_url.trim().trim_end_matches('/').to_string();
    let res = state
        .client
        .post(format!("{base}/api/auth/register-device"))
        .json(&serde_json::json!({
            "pin": pin,
            "deviceId": device_id,
            "name": device_name,
            "deviceType": "pc",
        }))
        .send()
        .await
        .map_err(|e| format!("Connection error: {e}"))?;

    let status = res.status();
    let data: RegisterResp = res
        .json()
        .await
        .map_err(|e| format!("Invalid server response ({status}): {e}"))?;

    if !status.is_success() || !data.ok {
        return Err(data
            .error
            .unwrap_or_else(|| format!("Auth failed ({status})")));
    }

    let mut cfg = state.config.lock().await;
    cfg.server_url = base;
    cfg.device_id = device_id.trim().to_string();
    cfg.device_name = device_name.trim().to_string();
    cfg.jwt = data.token;
    save_config(&cfg)?;
    let cloned = cfg.clone();
    drop(cfg);
    state
        .push_log(format!("Authenticated PC device: {}", cloned.device_name))
        .await;
    Ok(cloned)
}

#[tauri::command]
async fn trigger_sync_now(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
) -> Result<Vec<String>, String> {
    let cfg = state.config.lock().await.clone();
    let entries = sync::sync_once(&state.client, &cfg).await?;
    for entry in &entries {
        state.push_log(entry.clone()).await;
    }
    if !entries.is_empty() {
        let _ = app
            .notification()
            .builder()
            .title("VoidSync Downloaded")
            .body(entries.join("\n"))
            .show();
    }
    let _ = app.emit("voidsync://updated", ());
    Ok(entries)
}

#[tauri::command]
async fn upload_local_file(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    path: String,
) -> Result<String, String> {
    let cfg = state.config.lock().await.clone();
    let msg = uploader::upload_file_multipart(&state.client, &cfg, &PathBuf::from(path)).await?;
    state.push_log(msg.clone()).await;
    let _ = app.emit("voidsync://updated", ());
    Ok(msg)
}

#[tauri::command]
async fn pick_and_upload_file(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
) -> Result<Option<String>, String> {
    let app_clone = app.clone();
    let picked = tokio::task::spawn_blocking(move || app_clone.dialog().file().blocking_pick_file())
        .await
        .map_err(|e| e.to_string())?;

    let Some(file_path) = picked else {
        return Ok(None);
    };
    let path_buf = file_path.into_path().map_err(|e| e.to_string())?;
    let cfg = state.config.lock().await.clone();
    let msg = uploader::upload_file_multipart(&state.client, &cfg, &path_buf).await?;
    state.push_log(msg.clone()).await;
    let _ = app.emit("voidsync://updated", ());
    Ok(Some(msg))
}

#[tauri::command]
async fn pick_sandbox_folder(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
) -> Result<Option<String>, String> {
    let app_clone = app.clone();
    let picked =
        tokio::task::spawn_blocking(move || app_clone.dialog().file().blocking_pick_folder())
            .await
            .map_err(|e| e.to_string())?;

    let Some(folder) = picked else {
        return Ok(None);
    };
    let folder_str = folder
        .into_path()
        .map_err(|e| e.to_string())?
        .to_string_lossy()
        .to_string();

    let mut cfg = state.config.lock().await;
    cfg.sandbox_dir = folder_str.clone();
    save_config(&cfg)?;
    Ok(Some(folder_str))
}

#[tauri::command]
async fn toggle_context_menu(
    state: State<'_, AppState>,
    enabled: bool,
) -> Result<VoidConfig, String> {
    registry::set_context_menu(enabled)?;
    let mut cfg = state.config.lock().await;
    cfg.context_menu_enabled = enabled;
    save_config(&cfg)?;
    let cloned = cfg.clone();
    drop(cfg);
    state
        .push_log(format!(
            "Explorer Context Menu {}",
            if enabled { "enabled" } else { "disabled" }
        ))
        .await;
    Ok(cloned)
}

#[tauri::command]
async fn toggle_auto_start(
    state: State<'_, AppState>,
    enabled: bool,
) -> Result<VoidConfig, String> {
    registry::set_auto_start(enabled)?;
    let mut cfg = state.config.lock().await;
    cfg.auto_start = enabled;
    save_config(&cfg)?;
    let cloned = cfg.clone();
    drop(cfg);
    state
        .push_log(format!(
            "Windows Boot Auto-Start {}",
            if enabled { "enabled" } else { "disabled" }
        ))
        .await;
    Ok(cloned)
}

#[tauri::command]
async fn open_sandbox_folder(state: State<'_, AppState>) -> Result<(), String> {
    let dir = state.config.lock().await.sandbox_dir.clone();
    let _ = std::fs::create_dir_all(&dir);
    #[cfg(windows)]
    {
        std::process::Command::new("explorer")
            .arg(&dir)
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

fn run_cli_send(paths: Vec<String>) -> i32 {
    let cfg = load_config();
    let client = Client::builder()
        .timeout(std::time::Duration::from_secs(3600))
        .build()
        .unwrap_or_else(|_| Client::new());
    let rt = tokio::runtime::Runtime::new().expect("tokio runtime");
    let mut exit_code = 0;
    for p in paths {
        let res = rt.block_on(uploader::upload_file_multipart(&client, &cfg, PathBuf::from(&p).as_path()));
        let line = match res {
            Ok(msg) => format!("[{}] OK: {msg}\n", chrono::Local::now().to_rfc3339()),
            Err(err) => {
                exit_code = 1;
                format!("[{}] ERR ({p}): {err}\n", chrono::Local::now().to_rfc3339())
            }
        };
        let log_file = config::app_data_dir().join("send.log");
        let _ = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(log_file)
            .and_then(|mut f| std::io::Write::write_all(&mut f, line.as_bytes()));
    }
    exit_code
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if let Some(idx) = args.iter().position(|a| a == "--send") {
        let targets: Vec<String> = args.iter().skip(idx + 1).cloned().collect();
        if !targets.is_empty() {
            let code = run_cli_send(targets);
            std::process::exit(code);
        }
    }

    let start_minimized = args.iter().any(|a| a == "--minimized");
    let initial_cfg = load_config();
    let client = Client::builder()
        .timeout(std::time::Duration::from_secs(3600))
        .build()
        .unwrap_or_else(|_| Client::new());

    let app_state = AppState {
        config: Arc::new(Mutex::new(initial_cfg)),
        logs: Arc::new(Mutex::new(VecDeque::from([format!(
            "[{}] VoidSync started",
            chrono::Local::now().format("%H:%M:%S")
        )]))),
        client,
    };

    let bg_state = app_state.clone();

    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_notification::init())
        .manage(app_state)
        .setup(move |app| {
            if start_minimized {
                if let Some(win) = app.get_webview_window("main") {
                    let _ = win.hide();
                }
            }

            // System Tray setup
            let open_item = MenuItemBuilder::with_id("open", "Open VoidSync").build(app)?;
            let sync_item = MenuItemBuilder::with_id("sync", "Sync Now").build(app)?;
            let folder_item =
                MenuItemBuilder::with_id("folder", "Open Sandbox Folder").build(app)?;
            let quit_item = MenuItemBuilder::with_id("quit", "Quit VoidSync").build(app)?;

            let menu = MenuBuilder::new(app)
                .item(&open_item)
                .item(&sync_item)
                .item(&folder_item)
                .separator()
                .item(&quit_item)
                .build()?;

            let icon = app.default_window_icon().cloned().expect("app icon");
            let state_for_menu = bg_state.clone();

            TrayIconBuilder::new()
                .icon(icon)
                .tooltip("VoidSync — Personal Cloud Dropzone")
                .menu(&menu)
                .on_menu_event(move |app_handle, event| match event.id().as_ref() {
                    "open" => {
                        if let Some(win) = app_handle.get_webview_window("main") {
                            let _ = win.show();
                            let _ = win.set_focus();
                        }
                    }
                    "sync" => {
                        let st = state_for_menu.clone();
                        let ah = app_handle.clone();
                        tauri::async_runtime::spawn(async move {
                            let cfg = st.config.lock().await.clone();
                            if let Ok(entries) = sync::sync_once(&st.client, &cfg).await {
                                for e in entries {
                                    st.push_log(e).await;
                                }
                                let _ = ah.emit("voidsync://updated", ());
                            }
                        });
                    }
                    "folder" => {
                        let st = state_for_menu.clone();
                        tauri::async_runtime::spawn(async move {
                            let dir = st.config.lock().await.sandbox_dir.clone();
                            let _ = std::fs::create_dir_all(&dir);
                            #[cfg(windows)]
                            {
                                let _ = std::process::Command::new("explorer").arg(&dir).spawn();
                            }
                        });
                    }
                    "quit" => {
                        app_handle.exit(0);
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        let app_handle = tray.app_handle();
                        if let Some(win) = app_handle.get_webview_window("main") {
                            let _ = win.show();
                            let _ = win.set_focus();
                        }
                    }
                })
                .build(app)?;

            // Background 15-second sync polling loop
            let poll_handle = app.handle().clone();
            let poll_state = bg_state.clone();
            tauri::async_runtime::spawn(async move {
                loop {
                    let cfg = poll_state.config.lock().await.clone();
                    let wait_secs = cfg.poll_interval_secs.max(5);
                    if cfg.jwt.is_some() {
                        match sync::sync_once(&poll_state.client, &cfg).await {
                            Ok(entries) if !entries.is_empty() => {
                                for e in &entries {
                                    poll_state.push_log(e.clone()).await;
                                }
                                let _ = poll_handle
                                    .notification()
                                    .builder()
                                    .title("VoidSync — File Synced")
                                    .body(entries.join("\n"))
                                    .show();
                                let _ = poll_handle.emit("voidsync://updated", ());
                            }
                            Err(err) => {
                                poll_state.push_log(format!("Sync warning: {err}")).await;
                                let _ = poll_handle.emit("voidsync://updated", ());
                            }
                            _ => {}
                        }
                    }
                    tokio::time::sleep(std::time::Duration::from_secs(wait_secs)).await;
                }
            });

            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                // Keep running silently in Windows System Tray
                let _ = window.hide();
                api.prevent_close();
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_config,
            get_sync_logs,
            save_settings,
            register_device,
            trigger_sync_now,
            upload_local_file,
            pick_and_upload_file,
            pick_sandbox_folder,
            toggle_context_menu,
            toggle_auto_start,
            open_sandbox_folder,
        ])
        .run(tauri::generate_context!())
        .expect("error while running VoidSync");
}
