//! Floating contextual timeline action bar for selected clips on touch tablets.

use egui::{Color32, Context, CornerRadius, FontId, Pos2, Rect, Sense, Stroke, StrokeKind, Ui, vec2};
use serde_json::json;

use crate::FilmcraftApp;

const CHIP_HEIGHT: f32 = 38.0;
const BOTTOM_CLEARANCE: f32 = 76.0;

struct BarColors {
    bg: Color32,
    border: Color32,
    chip_idle: Color32,
    chip_hover: Color32,
    chip_border: Color32,
    text: Color32,
    danger_bg: Color32,
    danger_border: Color32,
    danger_text: Color32,
    divider: Color32,
}

fn bar_colors(app: &FilmcraftApp) -> BarColors {
    let t = &app.tokens;
    if app.ui.dark {
        BarColors {
            bg: Color32::from_rgba_unmultiplied(24, 26, 31, 244),
            border: Color32::from_white_alpha(24),
            chip_idle: Color32::from_rgba_unmultiplied(42, 45, 52, 224),
            chip_hover: Color32::from_rgba_unmultiplied(58, 62, 72, 236),
            chip_border: Color32::from_white_alpha(20),
            text: t.text,
            danger_bg: Color32::from_rgba_unmultiplied(127, 29, 29, 170),
            danger_border: Color32::from_rgba_unmultiplied(248, 113, 113, 110),
            danger_text: Color32::from_rgb(254, 202, 202),
            divider: Color32::from_white_alpha(26),
        }
    } else {
        BarColors {
            bg: Color32::from_rgba_unmultiplied(250, 250, 252, 246),
            border: Color32::from_black_alpha(24),
            chip_idle: Color32::from_rgba_unmultiplied(234, 237, 242, 238),
            chip_hover: Color32::from_rgba_unmultiplied(220, 224, 233, 244),
            chip_border: Color32::from_black_alpha(20),
            text: t.text,
            danger_bg: Color32::from_rgba_unmultiplied(254, 226, 226, 235),
            danger_border: Color32::from_rgba_unmultiplied(220, 38, 38, 95),
            danger_text: Color32::from_rgb(185, 28, 28),
            divider: Color32::from_black_alpha(24),
        }
    }
}

/// Render a tactile floating action bar at the bottom-center when timeline clips are selected.
pub fn show(app: &mut FilmcraftApp, ctx: &Context) {
    let touch_active = cfg!(target_os = "android") || app.ui.touch_mods.visible;
    if !touch_active || app.session.state.selection.is_empty() {
        return;
    }

    let screen = ctx.content_rect();
    let est_width = 396.0;
    let bar_h = CHIP_HEIGHT + 12.0;
    let at = resolve_center_origin(screen, est_width, bar_h);
    let colors = bar_colors(app);
    let mut picked: Option<&'static str> = None;

    egui::Area::new(egui::Id::unique("filmcraft_timeline_selection_bar"))
        .order(egui::Order::Foreground)
        .fixed_pos(at)
        .show(ctx, |ui| {
            egui::Frame::new()
                .fill(colors.bg)
                .stroke(Stroke::new(1.0, colors.border))
                .corner_radius(CornerRadius::same(14))
                .inner_margin(egui::Margin::symmetric(8, 6))
                .shadow(egui::Shadow {
                    offset: [0, 6],
                    blur: 20,
                    spread: 0,
                    color: Color32::from_black_alpha(56),
                })
                .show(ui, |ui| {
                    ui.horizontal(|ui| {
                        ui.spacing_mut().item_spacing.x = 5.0;
                        for (label, w, cmd) in [
                            ("Copy", 54.0, "edit.copy"),
                            ("Cut", 46.0, "edit.cut"),
                            ("Paste", 56.0, "edit.paste"),
                            ("Split", 52.0, "sequence.addEdit"),
                        ] {
                            if draw_chip(ui, label, w, &colors, false) {
                                picked = Some(cmd);
                            }
                        }
                        draw_divider(ui, &colors);
                        if draw_chip(ui, "Ripple", 60.0, &colors, true) {
                            picked = Some("edit.rippleDelete");
                        }
                        if draw_chip(ui, "Delete", 62.0, &colors, true) {
                            picked = Some("edit.clear");
                        }
                    });
                });
        });

    if let Some(cmd) = picked {
        let _ = app.session.execute(cmd, json!({}));
    }
}

pub(crate) fn resolve_center_origin(screen: Rect, width: f32, height: f32) -> Pos2 {
    let x = ((screen.center().x - width * 0.5).max(screen.left() + 12.0))
        .min((screen.right() - width - 12.0).max(screen.left() + 12.0));
    let y = (screen.bottom() - height - BOTTOM_CLEARANCE).max(screen.top() + 12.0);
    Pos2::new(x, y)
}

fn draw_chip(ui: &mut Ui, label: &str, width: f32, colors: &BarColors, danger: bool) -> bool {
    let (rect, resp) = ui.allocate_exact_size(vec2(width, CHIP_HEIGHT), Sense::click());
    let (bg, border, text) = if danger {
        (colors.danger_bg, colors.danger_border, colors.danger_text)
    } else if resp.is_pointer_button_down_on() || resp.hovered() {
        (colors.chip_hover, colors.chip_border, colors.text)
    } else {
        (colors.chip_idle, colors.chip_border, colors.text)
    };
    let painter = ui.painter();
    painter.rect(rect, CornerRadius::same(9), bg, Stroke::new(1.0, border), StrokeKind::Inside);
    painter.text(rect.center(), egui::Align2::CENTER_CENTER, label, FontId::proportional(11.0), text);
    resp.clicked()
}

fn draw_divider(ui: &mut Ui, colors: &BarColors) {
    let (rect, _) = ui.allocate_exact_size(vec2(5.0, CHIP_HEIGHT), Sense::hover());
    let x = rect.center().x;
    ui.painter().line_segment(
        [Pos2::new(x, rect.top() + 8.0), Pos2::new(x, rect.bottom() - 8.0)],
        Stroke::new(1.0, colors.divider),
    );
}
