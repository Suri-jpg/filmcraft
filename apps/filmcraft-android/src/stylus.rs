//! Android tablet stylus (S Pen / USI / MPP) and multi-touch pointer translator for FilmCraft.
//!
//! Converts Android `MotionEvent` samples (including 240 Hz historical coalesced points) into
//! `egui::Event`s with strict palm rejection, barrel button secondary click, and multi-touch.

use std::time::{Duration, Instant};

use egui::{Event, Modifiers, MouseWheelSource, MouseWheelUnit, PointerButton, Pos2, TouchDeviceId, TouchId, TouchPhase};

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
    fingers: Vec<(i32, Pos2)>,
    two_finger_active: bool,
    prev_mid: Option<Pos2>,
    prev_dist: Option<f32>,
    finger_down: Option<(i32, Pos2, Instant)>,
    long_press_fired: bool,
    primary: Option<i32>,
    button: Option<PointerButton>,
}

impl AndroidPointers {
    pub fn push_batch(&mut self, batch: MotionBatch) {
        self.queued.push(batch);
    }

    pub fn has_pending_long_press(&self) -> bool {
        self.finger_down.is_some() && !self.long_press_fired
    }

    pub fn drain_events(&mut self, pixels_per_point: f32) -> Vec<Event> {
        let scale = if pixels_per_point.is_finite() && pixels_per_point > 0.0 { pixels_per_point } else { 1.0 };
        let batches = std::mem::take(&mut self.queued);
        let mut out = Vec::new();
        for batch in batches {
            self.process_batch(&batch, scale, &mut out);
        }
        self.check_long_press(&mut out);
        out
    }

    fn check_long_press(&mut self, out: &mut Vec<Event>) {
        let Some((id, start_pos, t0)) = self.finger_down else {
            return;
        };
        if self.long_press_fired || self.two_finger_active || self.fingers.len() != 1 {
            return;
        }
        if t0.elapsed() < Duration::from_millis(450) {
            return;
        }
        self.long_press_fired = true;
        self.finger_down = None;
        if self.primary == Some(id) {
            self.emit_release(start_pos, out);
        }
        out.push(Event::PointerMoved(start_pos));
        out.push(Event::PointerButton {
            pos: start_pos,
            button: PointerButton::Secondary,
            pressed: true,
            modifiers: Modifiers::NONE,
        });
        out.push(Event::PointerButton {
            pos: start_pos,
            button: PointerButton::Secondary,
            pressed: false,
            modifiers: Modifiers::NONE,
        });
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
            ACTION_DOWN | ACTION_POINTER_DOWN => self.on_finger_down(id, pos, force, out),
            ACTION_MOVE => self.on_finger_move(batch, id, pos, force, scale, out),
            ACTION_UP | ACTION_POINTER_UP | ACTION_CANCEL => self.on_finger_up(batch.action, id, pos, force, out),
            _ => {}
        }
    }

    fn on_finger_down(&mut self, id: i32, pos: Pos2, force: Option<f32>, out: &mut Vec<Event>) {
        self.upsert_finger(id, pos);
        out.push(touch_ev(FINGER_DEVICE, id, TouchPhase::Start, pos, force));
        if self.fingers.len() >= 2 {
            self.finger_down = None;
            self.long_press_fired = false;
            if self.primary.is_some() {
                self.emit_release(pos, out);
                out.push(Event::PointerGone);
            }
            self.two_finger_active = true;
            let (mid, dist) = two_finger_metrics(&self.fingers);
            self.prev_mid = Some(mid);
            self.prev_dist = Some(dist);
        } else if !self.two_finger_active && self.primary.is_none() {
            self.finger_down = Some((id, pos, Instant::now()));
            self.long_press_fired = false;
            self.emit_press(id, pos, PointerButton::Primary, out);
        }
    }

    fn on_finger_move(
        &mut self,
        batch: &MotionBatch,
        id: i32,
        pos: Pos2,
        force: Option<f32>,
        scale: f32,
        out: &mut Vec<Event>,
    ) {
        if !self.upsert_existing_finger(id, pos) {
            return;
        }
        if self.two_finger_active {
            out.push(touch_ev(FINGER_DEVICE, id, TouchPhase::Move, pos, force));
            self.emit_two_finger_wheel_and_zoom(out);
            return;
        }
        if let Some((fid, start_pos, _)) = self.finger_down
            && fid == id
            && pos.distance(start_pos) > 10.0
        {
            self.finger_down = None;
        }
        if self.long_press_fired {
            return;
        }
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

    fn on_finger_up(&mut self, action: i32, id: i32, pos: Pos2, force: Option<f32>, out: &mut Vec<Event>) {
        let phase = if action == ACTION_CANCEL { TouchPhase::Cancel } else { TouchPhase::End };
        if let Some(idx) = self.fingers.iter().position(|(f, _)| *f == id) {
            self.fingers.remove(idx);
            out.push(touch_ev(FINGER_DEVICE, id, phase, pos, force));
        }
        if self.fingers.len() < 2 {
            self.prev_mid = None;
            self.prev_dist = None;
        }
        if self.fingers.is_empty() {
            self.two_finger_active = false;
            self.finger_down = None;
            self.long_press_fired = false;
        }
        if self.primary == Some(id) {
            self.emit_release(pos, out);
            out.push(Event::PointerGone);
        }
    }

    fn upsert_finger(&mut self, id: i32, pos: Pos2) {
        if let Some(entry) = self.fingers.iter_mut().find(|(f, _)| *f == id) {
            entry.1 = pos;
        } else {
            self.fingers.push((id, pos));
        }
    }

    fn upsert_existing_finger(&mut self, id: i32, pos: Pos2) -> bool {
        if let Some(entry) = self.fingers.iter_mut().find(|(f, _)| *f == id) {
            entry.1 = pos;
            true
        } else {
            false
        }
    }

    fn emit_two_finger_wheel_and_zoom(&mut self, out: &mut Vec<Event>) {
        if self.fingers.len() < 2 {
            return;
        }
        let (mid, dist) = two_finger_metrics(&self.fingers);
        if let Some(pm) = self.prev_mid {
            let delta = mid - pm;
            if delta.length_sq() > 0.01 {
                out.push(Event::MouseWheel {
                    unit: MouseWheelUnit::Point,
                    delta,
                    phase: TouchPhase::Move,
                    modifiers: Modifiers::NONE,
                    source: MouseWheelSource::Trackpad,
                });
            }
        }
        if let Some(pd) = self.prev_dist
            && pd > 10.0
            && dist > 10.0
        {
            let ratio = (dist / pd).clamp(0.5, 2.0);
            if (ratio - 1.0).abs() > 0.002 {
                out.push(Event::Zoom(ratio));
            }
        }
        self.prev_mid = Some(mid);
        self.prev_dist = Some(dist);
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
            ACTION_UP | ACTION_CANCEL if self.primary == Some(id) => {
                self.emit_release(pos, out);
            }
            ACTION_HOVER_EXIT if self.primary.is_none() => {
                out.push(Event::PointerGone);
            }
            _ => {}
        }
    }

    fn cancel_fingers(&mut self, pos: Pos2, out: &mut Vec<Event>) {
        for (id, _) in std::mem::take(&mut self.fingers) {
            out.push(touch_ev(FINGER_DEVICE, id, TouchPhase::Cancel, pos, None));
            if self.primary == Some(id) {
                self.emit_release(pos, out);
                out.push(Event::PointerGone);
            }
        }
        self.two_finger_active = false;
        self.prev_mid = None;
        self.prev_dist = None;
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

fn two_finger_metrics(fingers: &[(i32, Pos2)]) -> (Pos2, f32) {
    let (p0, p1) = (fingers[0].1, fingers[1].1);
    let mid = Pos2::new((p0.x + p1.x) * 0.5, (p0.y + p1.y) * 0.5);
    (mid, p0.distance(p1))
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

    #[test]
    fn two_finger_scroll_cancels_primary_and_emits_wheel_and_zoom() {
        let mut ptrs = AndroidPointers::default();
        ptrs.push_batch(MotionBatch {
            action: ACTION_DOWN,
            pointer_id: 1,
            tool_type: TOOL_TYPE_FINGER,
            buttons: 0,
            samples: vec![sample(100.0, 200.0, 1.0)],
        });
        ptrs.drain_events(1.0);

        ptrs.push_batch(MotionBatch {
            action: ACTION_POINTER_DOWN,
            pointer_id: 2,
            tool_type: TOOL_TYPE_FINGER,
            buttons: 0,
            samples: vec![sample(200.0, 200.0, 1.0)],
        });
        let down_evs = ptrs.drain_events(1.0);
        assert!(down_evs.iter().any(|e| matches!(e, Event::PointerButton { pressed: false, .. })));
        assert!(down_evs.iter().any(|e| matches!(e, Event::PointerGone)));

        ptrs.push_batch(MotionBatch {
            action: ACTION_MOVE,
            pointer_id: 1,
            tool_type: TOOL_TYPE_FINGER,
            buttons: 0,
            samples: vec![sample(80.0, 160.0, 1.0)],
        });
        ptrs.push_batch(MotionBatch {
            action: ACTION_MOVE,
            pointer_id: 2,
            tool_type: TOOL_TYPE_FINGER,
            buttons: 0,
            samples: vec![sample(240.0, 160.0, 1.0)],
        });
        let move_evs = ptrs.drain_events(1.0);
        assert!(!move_evs.iter().any(|e| matches!(e, Event::PointerMoved(_))));
        assert!(move_evs.iter().any(|e| matches!(e, Event::MouseWheel { delta, .. } if delta.y < 0.0)));
        assert!(move_evs.iter().any(|e| matches!(e, Event::Zoom(z) if *z > 1.0)));
    }
}
