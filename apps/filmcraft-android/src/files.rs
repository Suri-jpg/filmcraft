//! Android Storage Access Framework (SAF) file dialog bridge for FilmCraft [`HostHooks::run_dialog`].

use std::collections::HashMap;
use std::path::Path;
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex};

use filmcraft_ui_egui::native_dialogs::FileDialog;

/// Callback bridge into `FilmCraftActivity` SAF intents.
pub trait SafBridge: Send + Sync {
    fn launch_open(&self, ticket: u64, multiple: bool, mime_types: &[String]);
    fn launch_save(&self, ticket: u64, file_name: &str, mime_type: &str);
    fn launch_folder(&self, ticket: u64);
}

#[derive(Default)]
pub struct NoopSafBridge;

impl SafBridge for NoopSafBridge {
    fn launch_open(&self, _ticket: u64, _multiple: bool, _mime_types: &[String]) {}
    fn launch_save(&self, _ticket: u64, _file_name: &str, _mime_type: &str) {}
    fn launch_folder(&self, _ticket: u64) {}
}

#[derive(Default)]
struct State {
    next_ticket: u64,
    waiters: HashMap<u64, Sender<Vec<String>>>,
}

/// Asynchronous SAF file dialog dispatcher for FilmCraft's `HostHooks::run_dialog`.
pub struct AndroidFiles {
    bridge: Arc<dyn SafBridge>,
    wake: Arc<dyn Fn() + Send + Sync>,
    state: Mutex<State>,
}

impl AndroidFiles {
    pub fn new(bridge: Arc<dyn SafBridge>, wake: Arc<dyn Fn() + Send + Sync>) -> Self {
        Self { bridge, wake, state: Mutex::new(State::default()) }
    }

    pub fn run_dialog(&self, dialog: FileDialog) -> Receiver<Vec<String>> {
        let (tx, rx) = mpsc::channel();
        let ticket = {
            let mut st = self.lock_state();
            st.next_ticket += 1;
            let id = st.next_ticket;
            st.waiters.insert(id, tx);
            id
        };

        match dialog {
            FileDialog::OpenFiles { exts } => {
                self.bridge.launch_open(ticket, true, &mimes_for_exts(&exts));
            }
            FileDialog::OpenFile { exts, .. } => {
                self.bridge.launch_open(ticket, false, &mimes_for_exts(&exts));
            }
            FileDialog::OpenProject => {
                self.bridge.launch_open(ticket, false, &["application/octet-stream".into(), "*/*".into()]);
            }
            FileDialog::SaveProject { name } => {
                self.bridge.launch_save(ticket, &name, "application/octet-stream");
            }
            FileDialog::SaveAs { name, exts, .. } => {
                let mime = exts.first().map_or("application/octet-stream", |e| ext_to_mime(e));
                self.bridge.launch_save(ticket, &name, mime);
            }
            FileDialog::Relink { exts, .. } => {
                self.bridge.launch_open(ticket, false, &mimes_for_exts(&exts));
            }
            FileDialog::Folder { .. } => {
                self.bridge.launch_folder(ticket);
            }
        }
        rx
    }

    pub fn on_saf_opened(&self, ticket: u64, local_paths: Vec<String>) {
        self.resolve(ticket, local_paths);
    }

    pub fn on_saf_saved(&self, ticket: u64, local_path: String) {
        self.resolve(ticket, vec![local_path]);
    }

    pub fn on_saf_cancelled(&self, ticket: u64) {
        self.resolve(ticket, Vec::new());
    }

    fn resolve(&self, ticket: u64, paths: Vec<String>) {
        let tx = self.lock_state().waiters.remove(&ticket);
        if let Some(tx) = tx {
            let _ = tx.send(paths);
        }
        (self.wake)();
    }

    fn lock_state(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }
}

fn mimes_for_exts(exts: &[String]) -> Vec<String> {
    let mut out = Vec::new();
    for ext in exts {
        let m = ext_to_mime(ext);
        if !out.iter().any(|existing| existing == m) {
            out.push(m.to_string());
        }
    }
    if out.is_empty() {
        out.push("*/*".to_string());
    }
    out
}

fn ext_to_mime(ext: &str) -> &'static str {
    let clean = ext.trim_start_matches('.');
    match Path::new("x").with_extension(clean).extension().and_then(|e| e.to_str()).unwrap_or("").to_ascii_lowercase().as_str() {
        "mp4" | "m4v" => "video/mp4",
        "mov" => "video/quicktime",
        "mkv" => "video/x-matroska",
        "webm" => "video/webm",
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "aac" | "m4a" => "audio/aac",
        "flac" => "audio/flac",
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "srt" | "vtt" => "text/plain",
        _ => "*/*",
    }
}

#[cfg(test)]
mod tests {
    use super::{AndroidFiles, SafBridge};
    use filmcraft_ui_egui::native_dialogs::FileDialog;
    use std::sync::{Arc, Mutex};

    #[test]
    fn saf_dialog_resolves_channel_and_wakes_ui() {
        #[derive(Default)]
        struct MockBridge {
            opened: Mutex<Vec<(u64, bool)>>,
        }
        impl SafBridge for MockBridge {
            fn launch_open(&self, ticket: u64, multiple: bool, _mime_types: &[String]) {
                self.opened.lock().unwrap().push((ticket, multiple));
            }
            fn launch_save(&self, _ticket: u64, _file_name: &str, _mime_type: &str) {}
            fn launch_folder(&self, _ticket: u64) {}
        }

        let bridge = Arc::new(MockBridge::default());
        let woke = Arc::new(Mutex::new(0usize));
        let woke_c = Arc::clone(&woke);
        let files = AndroidFiles::new(bridge.clone(), Arc::new(move || *woke_c.lock().unwrap() += 1));

        let rx = files.run_dialog(FileDialog::OpenFiles { exts: vec!["mp4".into(), "mov".into()] });
        let ticket = bridge.opened.lock().unwrap()[0].0;
        files.on_saf_opened(ticket, vec!["/files/saf_imports/clip.mp4".into()]);
        assert_eq!(rx.recv().unwrap(), vec!["/files/saf_imports/clip.mp4".to_string()]);
        assert_eq!(*woke.lock().unwrap(), 1);
    }
}
