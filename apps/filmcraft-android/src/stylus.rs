//! Android tablet stylus (S Pen / USI / MPP) and multi-touch pointer translator for FilmCraft.
//!
//! Converts Android `MotionEvent` samples (including 240 Hz historical coalesced points) into
//! `egui::Event`s with strict palm rejection, barrel button secondary click, and multi-touch.

use egui::{Event, Modifiers, PointerButton, Pos2, TouchDeviceId, TouchId, TouchPhase};

/// Separate `TouchDeviceId`s prevent egui from treating stylus + palm as a two-finger pinch.
pub const PEN_DEVICE: TouchDeviceId = TouchDeviceId(1);
pub const FINGER_DEVICE: TouchDeviceId = TouchDeviceId(2);

pub const TOOL_TYPE_FINGER: i32 = 1;
pub const TOOL_TYPE_STYLUS: i32 = 2;
pub const TOOL_TYPE_MOUSE: i32 = 3;
pub const TOOL_TYPE_ERASER: i32 = 4;

pub const ACTION_DOWN: i32 = 0;
pub const ACTION_UP: i32 = 1;
pub const ACTION_MOVE: i32 = 2;
pub const ACTION_CANCEL: i32 = 3;
pub const ACTION_POINTER_DOWN: i32 = 5;
pub const ACTION_POINTER_UP: i32 = 6;
pub const ACTION_HOVER_MOVE: i32 = 7;
pub const ACTION_HOVER_ENTER: i32 = 9;
pub const ACTION_HOVER_EXIT: i32 = 10;

pub const BUTTON_SECONDARY: i32 = 1 << 1;
pub const BUTTON_TERTIARY: i32 = 1 << 2;
pub const BUTTON_STYLUS_PRIMARY: i32 = 1 << 5;

pub const SAMPLE_STRIDE: usize = 5;

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct MotionSample {
    pub x_px: f32,
    pub y_px: f32,
    pub pressure: f32,
    pub tilt_rad: f32,
    pub orientation_rad: f32,
}

#[derive(Clone, Debug, PartialEq)]
pub struct MotionBatch {
    pub action: i32,
    pub pointer_id: i32,
    pub tool_type: i32,
    pub buttons: i32,
    pub samples: Vec<MotionSample>,
}

pub fn unpack_samples(raw: &[f32]) -> Vec<MotionSample> {
    raw.chunks_exact(SAMPLE_STRIDE)
        .map(|c| MotionSample { x_px: c[0], y_px: c[1], pressure: c[2], tilt_rad: c[3], orientation_rad: c[4] })
        .collect()
}

#[derive(Default)]
pub struct AndroidPointers {
    queued: Vec<MotionBatch>,
    pen: Option<i32>,
    pen_hovering: bool,
    fingers: Vec<i32>,
    primary: Option<i32>,
    button: Option<PointerButton>,
}

impl AndroidPointers {
    pub fn push_batch(&mut self, batch: MotionBatch) {
        self.queued.push(batch);
    }

    pub fn drain_events(&mut self, pixels_per_point: f32) -> Vec<Event> {
        let scale = if pixels_per_point.is_finite() && pixels_per_point > 0.0 { pixels_per_point } else { 1.0 };
        let batches = std::mem::take(&mut self.queued);
        let mut out = Vec::new();
        for batch in batches {
            self.process_batch(&batch, scale, &mut out);
        }
        out
    }

    fn process_batch(&mut self, batch: &MotionBatch, scale: f32, out: &mut Vec<Event>) {
        let Some(&last) = batch.samples.last() else {
            return;
        };
        let pos = Pos2::new(last.x_px / scale, last.y_px / scale);
        match batch.tool_type {
            TOOL_TYPE_STYLUS | TOOL_TYPE_ERASER => self.handle_stylus(batch, last, pos, scale, out),
            TOOL_TYPE_MOUSE => self.handle_mouse(batch, pos, out),
            _ => self.handle_finger(batch, last, pos, scale, out),
        }
    }

    fn handle_stylus(&mut self, batch: &MotionBatch, last: MotionSample, pos: Pos2, scale: f32, out: &mut Vec<Event>) {
        let id = batch.pointer_id;
        let barrel = (batch.buttons & BUTTON_STYLUS_PRIMARY) != 0;
        let button = if barrel { PointerButton::Secondary } else { PointerButton::Primary };
        let force = Some(last.pressure.clamp(0.0, 1.0));

        match batch.action {
            ACTION_DOWN | ACTION_POINTER_DOWN => {
                self.cancel_fingers(pos, out);
                self.pen = Some(id);
                self.pen_hovering = false;
                out.push(touch_ev(PEN_DEVICE, id, TouchPhase::Start, pos, force));
                self.emit_press(id, pos, button, out);
            }
            ACTION_MOVE if self.pen == Some(id) => {
                for s in batch.samples.iter().take(batch.samples.len().saturating_sub(1)) {
                    let pt = Pos2::new(s.x_px / scale, s.y_px / scale);
                    out.push(touch_ev(PEN_DEVICE, id, TouchPhase::Move, pt, Some(s.pressure.clamp(0.0, 1.0))));
                    out.push(Event::PointerMoved(pt));
                }
                out.push(touch_ev(PEN_DEVICE, id, TouchPhase::Move, pos, force));
                out.push(Event::PointerMoved(pos));
            }
            ACTION_HOVER_ENTER | ACTION_HOVER_MOVE => {
                self.pen_hovering = true;
                self.cancel_fingers(pos, out);
                if self.primary.is_none() {
                    out.push(Event::PointerMoved(pos));
                }
            }
            ACTION_HOVER_EXIT => {
                self.pen_hovering = false;
                if self.primary.is_none() {
                    out.push(Event::PointerGone);
                }
            }
            ACTION_UP | ACTION_POINTER_UP | ACTION_CANCEL => {
                let phase = if batch.action == ACTION_CANCEL { TouchPhase::Cancel } else { TouchPhase::End };
                if self.pen == Some(id) {
                    self.pen = None;
                    out.push(touch_ev(PEN_DEVICE, id, phase, pos, force));
                    if self.primary == Some(id) {
                        self.emit_release(pos, out);
                    }
                }
            }
            _ => {}
        }
    }

    fn handle_finger(&mut self, batch: &MotionBatch, last: MotionSample, pos: Pos2, scale: f32, out: &mut Vec<Event>) {
        if self.pen.is_some() || self.pen_hovering {
            return;
        }
        let id = batch.pointer_id;
        let force = Some(last.pressure.clamp(0.0, 1.0));
        match batch.action {
            ACTION_DOWN | ACTION_POINTER_DOWN => {
                if !self.fingers.contains(&id) {
                    self.fingers.push(id);
                }
                out.push(touch_ev(FINGER_DEVICE, id, TouchPhase::Start, pos, force));
                if self.primary.is_none() {
                    self.emit_press(id, pos, PointerButton::Primary, out);
                }
            }
            ACTION_MOVE if self.fingers.contains(&id) => {
                for s in batch.samples.iter().take(batch.samples.len().saturating_sub(1)) {
                    let pt = Pos2::new(s.x_px / scale, s.y_px / scale);
                    out.push(touch_ev(FINGER_DEVICE, id, TouchPhase::Move, pt, Some(s.pressure.clamp(0.0, 1.0))));
                    if self.primary == Some(id) {
                        out.push(Event::PointerMoved(pt));
                    }
                }
                out.push(touch_ev(FINGER_DEVICE, id, TouchPhase::Move, pos, force));
                if self.primary == Some(id) {
                    out.push(Event::PointerMoved(pos));
                }
            }
            ACTION_UP | ACTION_POINTER_UP | ACTION_CANCEL => {
                let phase = if batch.action == ACTION_CANCEL { TouchPhase::Cancel } else { TouchPhase::End };
                if let Some(idx) = self.fingers.iter().position(|&f| f == id) {
                    self.fingers.remove(idx);
                    out.push(touch_ev(FINGER_DEVICE, id, phase, pos, force));
                }
                if self.primary == Some(id) {
                    self.emit_release(pos, out);
                    out.push(Event::PointerGone);
                }
            }
            _ => {}
        }
    }

    fn handle_mouse(&mut self, batch: &MotionBatch, pos: Pos2, out: &mut Vec<Event>) {
        let id = batch.pointer_id;
        let button = if (batch.buttons & BUTTON_SECONDARY) != 0 {
            PointerButton::Secondary
        } else if (batch.buttons & BUTTON_TERTIARY) != 0 {
            PointerButton::Middle
        } else {
            PointerButton::Primary
        };
        match batch.action {
            ACTION_DOWN => self.emit_press(id, pos, button, out),
            ACTION_MOVE | ACTION_HOVER_MOVE | ACTION_HOVER_ENTER => out.push(Event::PointerMoved(pos)),
            ACTION_UP | ACTION_CANCEL => {
                if self.primary == Some(id) {
                    self.emit_release(pos, out);
                }
            }
            ACTION_HOVER_EXIT => {
                if self.primary.is_none() {
                    out.push(Event::PointerGone);
                }
            }
            _ => {}
        }
    }

    fn cancel_fingers(&mut self, pos: Pos2, out: &mut Vec<Event>) {
        for id in std::mem::take(&mut self.fingers) {
            out.push(touch_ev(FINGER_DEVICE, id, TouchPhase::Cancel, pos, None));
            if self.primary == Some(id) {
                self.emit_release(pos, out);
                out.push(Event::PointerGone);
            }
        }
    }

    fn emit_press(&mut self, id: i32, pos: Pos2, button: PointerButton, out: &mut Vec<Event>) {
        self.primary = Some(id);
        self.button = Some(button);
        out.push(Event::PointerMoved(pos));
        out.push(Event::PointerButton { pos, button, pressed: true, modifiers: Modifiers::NONE });
    }

    fn emit_release(&mut self, pos: Pos2, out: &mut Vec<Event>) {
        self.primary = None;
        if let Some(button) = self.button.take() {
            out.push(Event::PointerButton { pos, button, pressed: false, modifiers: Modifiers::NONE });
        }
    }
}

fn touch_ev(device: TouchDeviceId, id: i32, phase: TouchPhase, pos: Pos2, force: Option<f32>) -> Event {
    Event::Touch { device_id: device, id: TouchId::from(id as u64), phase, pos, force }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample(x: f32, y: f32, pressure: f32) -> MotionSample {
        MotionSample { x_px: x, y_px: y, pressure, tilt_rad: 0.0, orientation_rad: 0.0 }
    }

    #[test]
    fn palm_rejection_cancels_fingers_when_stylus_arrives() {
        let mut ptrs = AndroidPointers::default();
        ptrs.push_batch(MotionBatch {
            action: ACTION_DOWN,
            pointer_id: 1,
            tool_type: TOOL_TYPE_FINGER,
            buttons: 0,
            samples: vec![sample(100.0, 100.0, 1.0)],
        });
        assert!(!ptrs.drain_events(1.0).is_empty());

        ptrs.push_batch(MotionBatch {
            action: ACTION_DOWN,
            pointer_id: 2,
            tool_type: TOOL_TYPE_STYLUS,
            buttons: BUTTON_STYLUS_PRIMARY,
            samples: vec![sample(200.0, 200.0, 0.7)],
        });
        let evs = ptrs.drain_events(2.0);
        assert!(evs.iter().any(|e| matches!(e, Event::Touch { device_id, phase: TouchPhase::Cancel, .. } if *device_id == FINGER_DEVICE)));
        assert!(evs.iter().any(|e| matches!(e, Event::PointerButton { button: PointerButton::Secondary, pressed: true, .. })));
    }
}
