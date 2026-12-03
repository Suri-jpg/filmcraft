//! Android `AudioTrack` output backend implementing [`filmcraft_ui_egui::hooks::AudioOut`].

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use filmcraft_ui_egui::hooks::AudioOut;

use crate::jni_bridge;

const SAMPLE_RATE: u32 = 48_000;
const CHANNELS: usize = 2;

type FillFn = Box<dyn FnMut(&mut [f32], usize) + Send>;

struct AudioEngine {
    fill: Mutex<Option<FillFn>>,
    played_frames: AtomicU64,
    playing: AtomicBool,
}

static AUDIO: OnceLock<Arc<AudioEngine>> = OnceLock::new();

fn engine() -> &'static Arc<AudioEngine> {
    AUDIO.get_or_init(|| {
        Arc::new(AudioEngine {
            fill: Mutex::new(None),
            played_frames: AtomicU64::new(0),
            playing: AtomicBool::new(false),
        })
    })
}

/// Called from `FilmCraftActivity`'s dedicated `AudioTrack` thread via JNI.
pub fn fill_audio_buffer(out: &mut [f32]) {
    let eng = engine();
    if !eng.playing.load(Ordering::Acquire) {
        out.fill(0.0);
        return;
    }
    let mut guard = eng.fill.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(cb) = guard.as_mut() {
        cb(out, CHANNELS);
        let frames = (out.len() / CHANNELS) as u64;
        eng.played_frames.fetch_add(frames, Ordering::Relaxed);
    } else {
        out.fill(0.0);
    }
}

/// Native Android `AudioTrack` output for FilmCraft playback.
#[derive(Default)]
pub struct AndroidAudioOut;

impl AndroidAudioOut {
    pub fn new() -> Self {
        Self
    }
}

impl AudioOut for AndroidAudioOut {
    fn start(&mut self, fill: FillFn) -> Result<u32, String> {
        let eng = engine();
        {
            let mut guard = eng.fill.lock().unwrap_or_else(|e| e.into_inner());
            *guard = Some(fill);
        }
        eng.played_frames.store(0, Ordering::Release);
        eng.playing.store(true, Ordering::Release);
        jni_bridge::start_audio_out(SAMPLE_RATE, CHANNELS as i32)?;
        Ok(SAMPLE_RATE)
    }

    fn stop(&mut self) {
        let eng = engine();
        eng.playing.store(false, Ordering::Release);
        jni_bridge::stop_audio_out();
        let mut guard = eng.fill.lock().unwrap_or_else(|e| e.into_inner());
        *guard = None;
    }

    fn sample_rate(&self) -> u32 {
        SAMPLE_RATE
    }

    fn channels(&self) -> usize {
        CHANNELS
    }

    fn played_frames(&self) -> Option<u64> {
        let eng = engine();
        eng.playing.load(Ordering::Acquire).then(|| eng.played_frames.load(Ordering::Relaxed))
    }
}
