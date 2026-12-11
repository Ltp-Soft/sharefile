#[cfg(windows)]
mod platform {
    use winreg::enums::*;
    use winreg::RegKey;

    const CONTEXT_MENU_SUBKEY: &str = r"Software\Classes\*\shell\VoidDropzone";
    const RUN_SUBKEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
    const APP_RUN_NAME: &str = "VoidSync";

    pub fn set_context_menu(enabled: bool) -> Result<(), String> {
        let hkcu = RegKey::predef(HKEY_CURRENT_USER);
        if enabled {
            let exe = std::env::current_exe().map_err(|e| e.to_string())?;
            let exe_str = exe.to_string_lossy().to_string();

            let (shell_key, _) = hkcu
                .create_subkey(CONTEXT_MENU_SUBKEY)
                .map_err(|e| format!("Failed creating HKCU context key: {e}"))?;
            shell_key
                .set_value("", &"Send to Void Dropzone")
                .map_err(|e| e.to_string())?;
            shell_key
                .set_value("Icon", &format!("{exe_str},0"))
                .map_err(|e| e.to_string())?;

            let (cmd_key, _) = shell_key
                .create_subkey("command")
                .map_err(|e| format!("Failed creating command subkey: {e}"))?;
            cmd_key
                .set_value("", &format!("\"{exe_str}\" --send \"%1\""))
                .map_err(|e| e.to_string())?;
        } else {
            let _ = hkcu.delete_subkey_all(CONTEXT_MENU_SUBKEY);
        }
        Ok(())
    }

    pub fn set_auto_start(enabled: bool) -> Result<(), String> {
        let hkcu = RegKey::predef(HKEY_CURRENT_USER);
        let (run_key, _) = hkcu
            .create_subkey(RUN_SUBKEY)
            .map_err(|e| format!("Failed opening Run key: {e}"))?;
        if enabled {
            let exe = std::env::current_exe().map_err(|e| e.to_string())?;
            let exe_str = exe.to_string_lossy().to_string();
            run_key
                .set_value(APP_RUN_NAME, &format!("\"{exe_str}\" --minimized"))
                .map_err(|e| e.to_string())?;
        } else {
            let _ = run_key.delete_value(APP_RUN_NAME);
        }
        Ok(())
    }
}

#[cfg(not(windows))]
mod platform {
    pub fn set_context_menu(_enabled: bool) -> Result<(), String> {
        Ok(())
    }
    pub fn set_auto_start(_enabled: bool) -> Result<(), String> {
        Ok(())
    }
}

pub use platform::{set_auto_start, set_context_menu};
