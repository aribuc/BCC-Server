//! Rendert alle Seiten unsichtbar (Software-Renderer) als PNG – hell und dunkel. Nur mit Feature `shots`.

use std::{path::PathBuf, rc::Rc, time::Duration};

use slint::platform::software_renderer::{MinimalSoftwareWindow, PremultipliedRgbaColor, RepaintBufferType};
use slint::platform::{Platform, WindowAdapter};
use slint::{ComponentHandle, PhysicalSize};

struct Shots(Rc<MinimalSoftwareWindow>);

impl Platform for Shots {
    fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
}

pub fn run(dir: PathBuf) {
    std::fs::create_dir_all(&dir).unwrap();
    let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    slint::platform::set_platform(Box::new(Shots(window.clone()))).unwrap();
    let (w, h) = (560u32, 440u32);
    window.set_size(PhysicalSize::new(w, h));
    let ui = crate::SetupWindow::new().unwrap();
    ui.show().unwrap();
    ui.set_version(crate::install::VERSION.into());
    ui.set_location(r"C:\Users\Name\AppData\Local\Programs\MediaSorter".into());
    ui.set_status("Programmdateien werden kopiert …".into());
    ui.set_progress(0.62);
    ui.set_error("MediaSorter ist noch geöffnet. Bitte schließen und erneut versuchen.".into());
    ui.set_done_note("Du findest MediaSorter im Startmenü.".into());
    for (theme, force) in [("hell", 1), ("dunkel", 2)] {
        ui.global::<crate::Theme>().set_force(force);
        for page in [0, 1, 2, 3, 4, 5, 10, 11] {
            ui.set_page(page);
            // Neue Seiten entstehen erst beim Zeichnen: jedes Mal zeichnen, damit Animationen laufen.
            let mut buf = vec![PremultipliedRgbaColor::default(); (w * h) as usize];
            for _ in 0..14 {
                slint::platform::update_timers_and_animations();
                window.request_redraw();
                window.draw_if_needed(|r| {
                    r.render(&mut buf, w as usize);
                });
                std::thread::sleep(Duration::from_millis(70));
            }
            slint::platform::update_timers_and_animations();
            window.request_redraw();
            window.draw_if_needed(|r| {
                r.render(&mut buf, w as usize);
            });
            let mut img = image::RgbaImage::new(w, h);
            for (i, p) in buf.iter().enumerate() {
                img.put_pixel(i as u32 % w, i as u32 / w, image::Rgba([p.red, p.green, p.blue, 255]));
            }
            img.save(dir.join(format!("{theme}-{page}.png"))).unwrap();
        }
    }
}
