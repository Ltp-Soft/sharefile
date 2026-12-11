use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VoidConfig {
    pub server_url: String,
    pub device_id: String,
    pub device_name: String,
    pub jwt: Option<String>,
    pub sandbox_dir: String,
    pub poll_interval_secs: u64,
    pub auto_start: bool,
    pub context_menu_enabled: bool,
}

impl Default for VoidConfig {
    fn default() -> Self {
        let default_sandbox = if Path::new("D:\\").exists() {
            "D:\\VoidDropzone".to_string()
        } else {
            let home = std::env::var("USERPROFILE").unwrap_or_else(|_| "C:\\VoidDropzone".to_string());
            PathBuf::from(home)
                .join("VoidDropzone")
                .to_string_lossy()
                .to_string()
        };

        let host_name = std::env::var("COMPUTERNAME")
            .unwrap_or_else(|_| "PC-WINDOWS".to_string())
            .trim()
            .to_string();

        Self {
            server_url: "https://void.ltp-soft.com".to_string(),
            device_id: format!("pc-{}", host_name.to_lowercase().replace(' ', "-")),
            device_name: host_name,
            jwt: None,
            sandbox_dir: default_sandbox,
            poll_interval_secs: 15,
            auto_start: false,
            context_menu_enabled: false,
        }
    }
}

pub fn app_data_dir() -> PathBuf {
    let base = std::env::var("APPDATA")
        .or_else(|_| std::env::var("HOME"))
        .unwrap_or_else(|_| ".".to_string());
    let dir = PathBuf::from(base).join("VoidSync");
    let _ = fs::create_dir_all(&dir);
    dir
}

pub fn config_path() -> PathBuf {
    app_data_dir().join("config.json")
}

pub fn load_config() -> VoidConfig {
    let path = config_path();
    if let Ok(raw) = fs::read_to_string(&path) {
        if let Ok(cfg) = serde_json::from_str::<VoidConfig>(&raw) {
            return cfg;
        }
    }
    let def = VoidConfig::default();
    let _ = save_config(&def);
    def
}

pub fn save_config(cfg: &VoidConfig) -> Result<(), String> {
    let path = config_path();
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let json = serde_json::to_string_pretty(cfg).map_err(|e| e.to_string())?;
    fs::write(&path, json).map_err(|e| e.to_string())
}
