//! Android `eframe` shell hosting [`FilmcraftApp`].

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

use eframe::egui_wgpu::{WgpuConfiguration, WgpuSetup};
use egui::{Event, Key, Modifiers};
use filmcraft_engine::Session;
use filmcraft_engine::autosave::AutosaveConfig;
use filmcraft_ui_egui::FilmcraftApp;
use winit::platform::android::activity::{AndroidApp, AndroidAppWaker};

use crate::files::AndroidFiles;
use crate::jni_bridge::{self, JniSafBridge};
use crate::stylus::{AndroidPointers, MotionBatch};

pub struct ShellHub {
    pointers: Mutex<AndroidPointers>,
    ime_events: Mutex<Vec<Event>>,
    files: Mutex<Option<Arc<AndroidFiles>>>,
    ctx: Mutex<Option<egui::Context>>,
    waker: Mutex<Option<AndroidAppWaker>>,
    safe_area_px: Mutex<[f32; 4]>,
    hardware_keyboard: AtomicBool,
    incoming_files: Mutex<Vec<Vec<String>>>,
    pause_flush: AtomicBool,
}

static HUB: OnceLock<Arc<ShellHub>> = OnceLock::new();

pub fn hub() -> Arc<ShellHub> {
    Arc::clone(HUB.get_or_init(|| {
        Arc::new(ShellHub {
            pointers: Mutex::new(AndroidPointers::default()),
            ime_events: Mutex::new(Vec::new()),
            files: Mutex::new(None),
            ctx: Mutex::new(None),
            waker: Mutex::new(None),
            safe_area_px: Mutex::new([0.0; 4]),
            hardware_keyboard: AtomicBool::new(false),
            incoming_files: Mutex::new(Vec::new()),
            pause_flush: AtomicBool::new(false),
        })
    }))
}

impl ShellHub {
    pub fn reset_for_relaunch(&self, waker: AndroidAppWaker) {
        self.ime_events.lock().unwrap_or_else(|e| e.into_inner()).clear();
        *self.pointers.lock().unwrap_or_else(|e| e.into_inner()) = AndroidPointers::default();
        *self.waker.lock().unwrap_or_else(|e| e.into_inner()) = Some(waker);
    }

    pub fn wake(&self) {
        if let Some(ctx) = self.ctx.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            ctx.request_repaint();
        }
        if let Some(waker) = self.waker.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            waker.wake();
        }
    }

    pub fn push_motion(&self, batch: MotionBatch) {
        self.pointers.lock().unwrap_or_else(|e| e.into_inner()).push_batch(batch);
        self.wake();
    }

    pub fn push_text_commit(&self, text: String) {
        if !text.is_empty() {
            self.ime_events.lock().unwrap_or_else(|e| e.into_inner()).push(Event::Text(text));
            self.wake();
        }
    }

    pub fn push_key(&self, key_code: i32, pressed: bool, meta_state: i32) {
        let Some(key) = android_key_to_egui(key_code) else {
            return;
        };
        let modifiers = android_meta_to_modifiers(meta_state);
        if pressed
            && key == Key::V
            && modifiers.ctrl
            && let Some(text) = jni_bridge::get_clipboard_text()
            && !text.is_empty()
        {
            self.ime_events.lock().unwrap_or_else(|e| e.into_inner()).push(Event::Paste(text));
        }
        self.ime_events.lock().unwrap_or_else(|e| e.into_inner()).push(Event::Key {
            key,
            physical_key: Some(key),
            pressed,
            repeat: false,
            modifiers,
        });
        self.wake();
    }

    pub fn set_files(&self, files: Arc<AndroidFiles>) {
        *self.files.lock().unwrap_or_else(|e| e.into_inner()) = Some(files);
    }

    pub fn files(&self) -> Option<Arc<AndroidFiles>> {
        self.files.lock().unwrap_or_else(|e| e.into_inner()).clone()
    }

    pub fn set_safe_area_insets(&self, insets_px: [f32; 4]) {
        *self.safe_area_px.lock().unwrap_or_else(|e| e.into_inner()) = insets_px;
        self.wake();
    }

    pub fn set_hardware_keyboard(&self, connected: bool) {
        self.hardware_keyboard.store(connected, Ordering::Relaxed);
        self.wake();
    }

    pub fn hardware_keyboard(&self) -> bool {
        self.hardware_keyboard.load(Ordering::Relaxed)
    }

    pub fn push_incoming_files(&self, paths: Vec<String>) {
        if !paths.is_empty() {
            self.incoming_files.lock().unwrap_or_else(|e| e.into_inner()).push(paths);
            self.wake();
        }
    }

    pub fn take_incoming_files(&self) -> Vec<Vec<String>> {
        std::mem::take(&mut *self.incoming_files.lock().unwrap_or_else(|e| e.into_inner()))
    }

    pub fn request_pause_flush(&self) {
        self.pause_flush.store(true, Ordering::Relaxed);
        self.wake();
    }

    pub fn take_pause_flush(&self) -> bool {
        self.pause_flush.swap(false, Ordering::Relaxed)
    }
}

pub fn run_android(android_app: AndroidApp) -> Result<(), String> {
    let hub = hub();
    hub.reset_for_relaunch(android_app.create_waker());

    let mut wgpu_options = WgpuConfiguration::default();
    if let WgpuSetup::CreateNew(create) = &mut wgpu_options.wgpu_setup {
        create.instance_descriptor.backends = eframe::wgpu::Backends::VULKAN | eframe::wgpu::Backends::GL;
    }

    let options = eframe::NativeOptions { android_app: Some(android_app), wgpu_options, ..Default::default() };

    eframe::run_native(
        "FilmCraft",
        options,
        Box::new(move |cc| {
            let ctx = &cc.egui_ctx;
            *hub.ctx.lock().unwrap_or_else(|e| e.into_inner()) = Some(ctx.clone());

            filmcraft_ui_egui::framework::install_headless(ctx);
            filmcraft_ui_egui::install_ime_reset_callbacks(ctx);
            ctx.all_styles_mut(|s| {
                s.interaction.selectable_labels = false;
            });

            let wake_hub = Arc::clone(&hub);
            let files = Arc::new(AndroidFiles::new(Arc::new(JniSafBridge), Arc::new(move || wake_hub.wake())));
            hub.set_files(Arc::clone(&files));

            let mut session = Session::default();
            let files_dir = jni_bridge::get_files_dir().map(PathBuf::from);
            if let Some(ref dir) = files_dir {
                let cfg = AutosaveConfig::new(dir.join("autosave"));
                if let Err(e) = session.start_autosave(cfg) {
                    log::warn!("auto-save unavailable: {e}");
                }
            }
            let prefs_path = files_dir.map(|d| d.join("touch_modifiers.cfg"));

            let mut app = FilmcraftApp::new(session);
            app.audio = Some(Box::new(crate::audio::AndroidAudioOut::new()));
            app.ui.touch_mods.visible = true;
            if let Some(ref p) = prefs_path {
                app.ui.touch_mods.load_prefs(p);
            }
            app.ui.touch_mods.set_hardware_keyboard(hub.hardware_keyboard());
            if app.ui.workspace == "Editing" {
                app.ui.workspace = "Tablet".into();
                app.ui.dock = filmcraft_ui_egui::dock::workspace("Tablet");
            }
            app.hooks.run_dialog = Some(Box::new(move |dialog| files.run_dialog(dialog)));
            app.hooks.clipboard_text = Some(Box::new(jni_bridge::get_clipboard_text));
            app.hooks.open_url = Some(Box::new(jni_bridge::open_url));

            Ok(Box::new(AndroidShell { app, hub: Arc::clone(&hub), ime_open: false, keep_screen_on: false, prefs_path }))
        }),
    )
    .map_err(|e| format!("eframe android error: {e}"))
}

struct AndroidShell {
    app: FilmcraftApp,
    hub: Arc<ShellHub>,
    ime_open: bool,
    keep_screen_on: bool,
    prefs_path: Option<PathBuf>,
}

impl eframe::App for AndroidShell {
    fn logic(&mut self, ctx: &egui::Context, frame: &mut eframe::Frame) {
        for paths in self.hub.take_incoming_files() {
            let (projects, media): (Vec<String>, Vec<String>) = paths.into_iter().partition(|p| p.to_ascii_lowercase().ends_with(".fcproj"));
            if let Some(p) = projects.last()
                && let Err(e) = self.app.session.execute("file.open", serde_json::json!({"path": p}))
            {
                self.app.ui.status = e.to_string();
            }
            if !media.is_empty()
                && let Err(e) = self.app.session.execute("mediaBrowser.import", serde_json::json!({"paths": media, "imageSequence": false}))
            {
                self.app.ui.status = e.to_string();
            }
        }
        if self.hub.take_pause_flush() {
            if let Some(ref p) = self.prefs_path {
                self.app.ui.touch_mods.save_prefs(p);
            }
            self.app.session.poll_persistence();
        }
        let rendering = self.app.session.jobs.iter().any(|j| !j.progress.finished.load(Ordering::Relaxed));
        if rendering != self.keep_screen_on {
            self.keep_screen_on = rendering;
            jni_bridge::set_keep_screen_on(rendering);
        }
        self.app.logic(ctx, frame);
    }

    fn raw_input_hook(&mut self, ctx: &egui::Context, raw: &mut egui::RawInput) {
        let ppp = ctx.pixels_per_point();
        let scale = if ppp.is_finite() && ppp > 0.0 { ppp } else { 1.0 };
        let [l, t, r, b] = *self.hub.safe_area_px.lock().unwrap_or_else(|e| e.into_inner());
        raw.safe_area_insets = Some(egui::SafeAreaInsets(egui::epaint::MarginF32 {
            left: l / scale,
            top: t / scale,
            right: r / scale,
            bottom: b / scale,
        }));
        let (mut ptr_events, radial_pos, ptr_haptics) = {
            let mut p = self.hub.pointers.lock().unwrap_or_else(|e| e.into_inner());
            let evs = p.drain_events(ppp);
            let rad = p.take_radial_trigger();
            let haps = p.take_haptics();
            (evs, rad, haps)
        };
        raw.events.append(&mut ptr_events);
        if let Some(pos) = radial_pos {
            self.app.ui.touch_mods.toggle_radial(pos);
        }
        for kind in ptr_haptics {
            jni_bridge::perform_haptic(kind);
        }
        let mut ime = self.hub.ime_events.lock().unwrap_or_else(|e| e.into_inner());
        raw.events.append(&mut *ime);
        drop(ime);

        self.app.ui.touch_mods.set_hardware_keyboard(self.hub.hardware_keyboard());
        self.app.raw_input_hook(ctx, raw);
    }

    fn ui(&mut self, ui: &mut egui::Ui, frame: &mut eframe::Frame) {
        apply_tablet_ergonomics(ui.ctx(), &mut self.app.ui.touch_mods);
        self.app.ui(ui, frame);
        for kind in self.app.ui.touch_mods.take_haptics() {
            jni_bridge::perform_haptic(kind);
        }
        if self.app.ui.touch_mods.font_folder_requested {
            self.app.ui.touch_mods.font_folder_requested = false;
            jni_bridge::open_shared_fonts_picker();
        }
        if let Some(action) = self.app.ui.touch_mods.link_action_requested.take() {
            jni_bridge::handle_link_action(action);
        }
        if self.app.ui.touch_mods.dirty
            && let Some(ref p) = self.prefs_path
        {
            self.app.ui.touch_mods.save_prefs(p);
        }
        let egui_wants_kb = ui.ctx().egui_wants_keyboard_input();
        let hw_kb = self.hub.hardware_keyboard();
        let (wants_ime, copied) = ui.ctx().output(|o| {
            let copied = o.commands.iter().find_map(|cmd| match cmd {
                egui::OutputCommand::CopyText(text) => Some(text.clone()),
                _ => None,
            });
            ((o.ime.is_some() || egui_wants_kb) && !hw_kb, copied)
        });
        if let Some(text) = copied {
            let _ = jni_bridge::set_clipboard_text(&text);
        }
        if wants_ime != self.ime_open {
            self.ime_open = wants_ime;
            jni_bridge::set_soft_keyboard_visible(wants_ime);
        }
        if self.hub.pointers.lock().unwrap_or_else(|e| e.into_inner()).has_pending_timer() {
            ui.ctx().request_repaint_after(Duration::from_millis(20));
        }
    }

    fn on_exit(&mut self) {
        self.app.on_exit();
    }
}

fn apply_tablet_ergonomics(ctx: &egui::Context, touch_mods: &mut filmcraft_ui_egui::touch_modifiers::TouchModifiersState) {
    let narrow = ctx.content_rect().width() < 860.0;
    touch_mods.compact = narrow;
    ctx.all_styles_mut(|s| {
        s.interaction.selectable_labels = false;
        s.interaction.resize_grab_radius_side = 12.0;
        s.interaction.resize_grab_radius_corner = 16.0;
        s.spacing.interact_size.y = s.spacing.interact_size.y.max(if narrow { 25.0 } else { 28.0 });
        s.spacing.scroll.bar_width = if narrow { 10.0 } else { 12.0 };
        s.spacing.scroll.floating_width = if narrow { 8.0 } else { 10.0 };
    });
}

fn android_meta_to_modifiers(meta: i32) -> Modifiers {
    const META_ALT_ON: i32 = 0x02;
    const META_SHIFT_ON: i32 = 0x01;
    const META_CTRL_ON: i32 = 0x1000;
    let shift = (meta & META_SHIFT_ON) != 0;
    let alt = (meta & META_ALT_ON) != 0;
    let ctrl = (meta & META_CTRL_ON) != 0;
    Modifiers { alt, ctrl, shift, mac_cmd: ctrl, command: ctrl }
}

fn android_key_to_egui(code: i32) -> Option<Key> {
    match code {
        67 => Some(Key::Backspace),
        66 | 160 => Some(Key::Enter),
        61 => Some(Key::Tab),
        62 => Some(Key::Space),
        111 => Some(Key::Escape),
        112 => Some(Key::Delete),
        19 => Some(Key::ArrowUp),
        20 => Some(Key::ArrowDown),
        21 => Some(Key::ArrowLeft),
        22 => Some(Key::ArrowRight),
        55 => Some(Key::Comma),
        56 => Some(Key::Period),
        69 => Some(Key::Minus),
        70 => Some(Key::Equals),
        71 => Some(Key::OpenBracket),
        72 => Some(Key::CloseBracket),
        73 => Some(Key::Backslash),
        74 => Some(Key::Semicolon),
        75 => Some(Key::Quote),
        76 => Some(Key::Slash),
        81 => Some(Key::Plus),
        92 => Some(Key::PageUp),
        93 => Some(Key::PageDown),
        131..=142 => function_key((code - 131) as u8),
        122 => Some(Key::Home),
        123 => Some(Key::End),
        29..=54 => letter_key((code - 29) as u8),
        7..=16 => digit_key((code - 7) as u8),
        _ => None,
    }
}

fn letter_key(offset: u8) -> Option<Key> {
    match offset {
        0 => Some(Key::A),
        1 => Some(Key::B),
        2 => Some(Key::C),
        3 => Some(Key::D),
        4 => Some(Key::E),
        5 => Some(Key::F),
        6 => Some(Key::G),
        7 => Some(Key::H),
        8 => Some(Key::I),
        9 => Some(Key::J),
        10 => Some(Key::K),
        11 => Some(Key::L),
        12 => Some(Key::M),
        13 => Some(Key::N),
        14 => Some(Key::O),
        15 => Some(Key::P),
        16 => Some(Key::Q),
        17 => Some(Key::R),
        18 => Some(Key::S),
        19 => Some(Key::T),
        20 => Some(Key::U),
        21 => Some(Key::V),
        22 => Some(Key::W),
        23 => Some(Key::X),
        24 => Some(Key::Y),
        25 => Some(Key::Z),
        _ => None,
    }
}


fn function_key(offset: u8) -> Option<Key> {
    const FKEYS: [Key; 12] = [
        Key::F1, Key::F2, Key::F3, Key::F4, Key::F5, Key::F6,
        Key::F7, Key::F8, Key::F9, Key::F10, Key::F11, Key::F12,
    ];
    FKEYS.get(offset as usize).copied()
}

fn digit_key(offset: u8) -> Option<Key> {
    match offset {
        0 => Some(Key::Num0),
        1 => Some(Key::Num1),
        2 => Some(Key::Num2),
        3 => Some(Key::Num3),
        4 => Some(Key::Num4),
        5 => Some(Key::Num5),
        6 => Some(Key::Num6),
        7 => Some(Key::Num7),
        8 => Some(Key::Num8),
        9 => Some(Key::Num9),
        _ => None,
    }
}
