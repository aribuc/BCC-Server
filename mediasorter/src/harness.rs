//! Test-Harness (nur Debug-Builds): rendert die App unsichtbar mit dem
//! Software-Renderer und spielt ein Skript aus Eingaben und Screenshots ab.
//!
//! Start: `MS_HARNESS=skript.txt cargo run -- <ordner>`
//! Optional: `MS_HARNESS_SIZE=1440x900`, `MS_HARNESS_SCALE=1.0`
//!
//! Skriptbefehle (eine Zeile je Befehl, `#` = Kommentar):
//!   wait <ms>                 – warten (Animationen/Laden laufen weiter)
//!   move <x> <y>              – Maus bewegen (logische Pixel)
//!   click <x> <y>             – Linksklick         rclick <x> <y> – Rechtsklick
//!   dblclick <x> <y>          – Doppelklick
//!   press <x> <y> / release <x> <y>
//!   drag <x1> <y1> <x2> <y2>  – mit gedrückter linker Taste ziehen
//!   scroll <x> <y> <dy>       – Mausrad (dy > 0 = nach oben)
//!   key <name|zeichen>        – Taste (esc, enter, space, tab, left, right, up, down,
//!                               home, end, pageup, pagedown, delete, backspace, f1..f12)
//!   ctrl <taste> / shift <taste> / alt <taste> – Taste mit Modifier
//!   hold <ctrl|shift|alt> / unhold <ctrl|shift|alt> – Modifier halten (z. B. für Strg+Klick)
//!   type <text>               – Text tippen
//!   resize <w> <h>            – Fenstergröße ändern
//!   shot <datei.png>          – Screenshot speichern
//!   log <text>                – Text auf stdout ausgeben
//!   stat <name>               – Messwerte seit dem letzten `stat` ausgeben (Bilder, längste Pause, Rechenzeit, Speicher)
//!   quit                      – beenden (passiert sonst automatisch am Skriptende)

use std::{
    cell::{Cell, RefCell},
    collections::VecDeque,
    path::{Path, PathBuf},
    rc::Rc,
    sync::{Arc, Condvar, Mutex},
    time::{Duration, Instant},
};

use slint::{
    platform::{
        software_renderer::{MinimalSoftwareWindow, PremultipliedRgbaColor, RepaintBufferType},
        EventLoopProxy, Key, Platform, PointerEventButton, WindowAdapter, WindowEvent,
    },
    EventLoopError, LogicalPosition, PhysicalSize, PlatformError, SharedString,
};

enum Action {
    Wait(u64),
    Move(f32, f32),
    Click(f32, f32, PointerEventButton),
    DoubleClick(f32, f32),
    Press(f32, f32),
    Release(f32, f32),
    Drag(f32, f32, f32, f32),
    Scroll(f32, f32, f32),
    Key(SharedString, Option<Key>),
    Hold(Key, bool),
    Type(String),
    Resize(u32, u32),
    Shot(PathBuf),
    Log(String),
    Stat(String),
    Quit,
}

/// Messwerte seit dem letzten `stat`: Zeit, die der UI-Thread je Schleifenrunde gebraucht hat.
struct Stats {
    since: Instant,
    cpu: Duration,
    frames: u32,
    render: Duration,
    render_max: Duration,
    /// Ergebnisse der Hintergrund-Threads, Eingaben und Timer (alles außer Zeichnen)
    work: Duration,
    work_max: Duration,
    /// Runden, in denen Arbeit ohne Zeichnen länger als ein Bild (16 ms) gedauert hat
    late: u32,
}

impl Stats {
    fn new() -> Self {
        let zero = Duration::ZERO;
        Self {
            since: Instant::now(),
            cpu: cpu_time(),
            frames: 0,
            render: zero,
            render_max: zero,
            work: zero,
            work_max: zero,
            late: 0,
        }
    }

    fn add_work(&mut self, time: Duration) {
        self.work += time;
        self.work_max = self.work_max.max(time);
        self.late += (time > Duration::from_millis(16)) as u32;
    }

    fn print(&self, name: &str) {
        let ms = |d: Duration| d.as_secs_f64() * 1000.0;
        println!(
            "[messung] {name}: {:.0} ms, {} Bilder, Zeichnen {:.0} ms (max {:.1}), Arbeit {:.0} ms (max {:.1}, {} mal > 16 ms), CPU {:.0} ms, Speicher {} MB",
            ms(self.since.elapsed()),
            self.frames,
            ms(self.render),
            ms(self.render_max),
            ms(self.work),
            ms(self.work_max),
            self.late,
            ms(cpu_time().saturating_sub(self.cpu)),
            memory_mb(),
        );
    }
}

/// Rechenzeit des ganzen Programms (alle Threads); nur unter Linux.
fn cpu_time() -> Duration {
    let stat = std::fs::read_to_string("/proc/self/stat").unwrap_or_default();
    let fields: Vec<i64> = stat.rsplit(')').next().unwrap_or("").split_whitespace().filter_map(|f| f.parse().ok()).collect();
    // Nach dem Zustand (kein Zahlenfeld) sind utime/stime die Zahlen 11 und 12, in 1/100 s.
    Duration::from_millis((fields.get(10).unwrap_or(&0) + fields.get(11).unwrap_or(&0)).max(0) as u64 * 10)
}

fn memory_mb() -> u64 {
    let status = std::fs::read_to_string("/proc/self/status").unwrap_or_default();
    let line = status.lines().find(|line| line.starts_with("VmRSS:")).unwrap_or("");
    line.split_whitespace().nth(1).and_then(|kb| kb.parse::<u64>().ok()).unwrap_or(0) / 1024
}

fn parse_key(name: &str) -> Option<SharedString> {
    let key = match name.to_lowercase().as_str() {
        "esc" | "escape" => Key::Escape,
        "enter" | "return" => Key::Return,
        "space" => return Some(" ".into()),
        "tab" => Key::Tab,
        "backspace" => Key::Backspace,
        "delete" | "del" => Key::Delete,
        "left" => Key::LeftArrow,
        "right" => Key::RightArrow,
        "up" => Key::UpArrow,
        "down" => Key::DownArrow,
        "home" => Key::Home,
        "end" => Key::End,
        "pageup" => Key::PageUp,
        "pagedown" => Key::PageDown,
        "f1" => Key::F1,
        "f2" => Key::F2,
        "f3" => Key::F3,
        "f4" => Key::F4,
        "f5" => Key::F5,
        "f6" => Key::F6,
        "f7" => Key::F7,
        "f8" => Key::F8,
        "f9" => Key::F9,
        "f10" => Key::F10,
        "f11" => Key::F11,
        "f12" => Key::F12,
        _ => {
            let mut chars = name.chars();
            let first = chars.next()?;
            return chars.next().is_none().then(|| first.to_string().into());
        }
    };
    Some(key.into())
}

fn parse_modifier(name: &str) -> Option<Key> {
    match name.to_lowercase().as_str() {
        "ctrl" | "control" => Some(Key::Control),
        "shift" => Some(Key::Shift),
        "alt" => Some(Key::Alt),
        _ => None,
    }
}

fn parse_script(text: &str, base: &Path) -> Result<Vec<Action>, String> {
    let mut actions = Vec::new();
    for (number, line) in text.lines().enumerate() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let (command, rest) = line.split_once(char::is_whitespace).unwrap_or((line, ""));
        let rest = rest.trim();
        let nums: Vec<f32> = rest.split_whitespace().filter_map(|n| n.parse().ok()).collect();
        let need = |count: usize| -> Result<(), String> {
            if nums.len() >= count {
                Ok(())
            } else {
                Err(format!("Zeile {}: '{command}' braucht {count} Zahlen", number + 1))
            }
        };
        let action = match command {
            "wait" => {
                need(1)?;
                Action::Wait(nums[0] as u64)
            }
            "move" => {
                need(2)?;
                Action::Move(nums[0], nums[1])
            }
            "click" => {
                need(2)?;
                Action::Click(nums[0], nums[1], PointerEventButton::Left)
            }
            "rclick" => {
                need(2)?;
                Action::Click(nums[0], nums[1], PointerEventButton::Right)
            }
            "dblclick" => {
                need(2)?;
                Action::DoubleClick(nums[0], nums[1])
            }
            "press" => {
                need(2)?;
                Action::Press(nums[0], nums[1])
            }
            "release" => {
                need(2)?;
                Action::Release(nums[0], nums[1])
            }
            "drag" => {
                need(4)?;
                Action::Drag(nums[0], nums[1], nums[2], nums[3])
            }
            "scroll" => {
                need(3)?;
                Action::Scroll(nums[0], nums[1], nums[2])
            }
            "key" => Action::Key(
                parse_key(rest).ok_or_else(|| format!("Zeile {}: unbekannte Taste '{rest}'", number + 1))?,
                None,
            ),
            "ctrl" | "shift" | "alt" => Action::Key(
                parse_key(rest).ok_or_else(|| format!("Zeile {}: unbekannte Taste '{rest}'", number + 1))?,
                parse_modifier(command),
            ),
            "hold" | "unhold" => Action::Hold(
                parse_modifier(rest).ok_or_else(|| format!("Zeile {}: unbekannter Modifier '{rest}'", number + 1))?,
                command == "hold",
            ),
            "type" => Action::Type(rest.to_string()),
            "resize" => {
                need(2)?;
                Action::Resize(nums[0] as u32, nums[1] as u32)
            }
            "shot" => {
                let path = PathBuf::from(rest);
                Action::Shot(if path.is_absolute() { path } else { base.join(path) })
            }
            "log" => Action::Log(rest.to_string()),
            "stat" => Action::Stat(rest.to_string()),
            "quit" => Action::Quit,
            other => return Err(format!("Zeile {}: unbekannter Befehl '{other}'", number + 1)),
        };
        actions.push(action);
    }
    Ok(actions)
}

type Queue = Arc<(Mutex<(VecDeque<Box<dyn FnOnce() + Send>>, bool)>, Condvar)>;

struct Proxy(Queue);

impl EventLoopProxy for Proxy {
    fn quit_event_loop(&self) -> Result<(), EventLoopError> {
        let (lock, condvar) = &*self.0;
        lock.lock().map_err(|_| EventLoopError::EventLoopTerminated)?.1 = true;
        condvar.notify_all();
        Ok(())
    }

    fn invoke_from_event_loop(&self, event: Box<dyn FnOnce() + Send>) -> Result<(), EventLoopError> {
        let (lock, condvar) = &*self.0;
        lock.lock().map_err(|_| EventLoopError::EventLoopTerminated)?.0.push_back(event);
        condvar.notify_all();
        Ok(())
    }
}

struct HarnessPlatform {
    window: Rc<MinimalSoftwareWindow>,
    start: Instant,
    queue: Queue,
    actions: RefCell<VecDeque<Action>>,
    size: Cell<(u32, u32)>,
    stats: RefCell<Stats>,
}

impl HarnessPlatform {
    fn position(x: f32, y: f32) -> LogicalPosition {
        LogicalPosition::new(x, y)
    }

    fn dispatch(&self, event: WindowEvent) {
        self.window.dispatch_event(event);
        slint::platform::update_timers_and_animations();
    }

    fn render(&self) {
        let (width, height) = self.size.get();
        self.window.draw_if_needed(|renderer| {
            let mut buffer = vec![PremultipliedRgbaColor::default(); (width * height) as usize];
            let start = Instant::now();
            renderer.render(&mut buffer, width as usize);
            let time = start.elapsed();
            let mut stats = self.stats.borrow_mut();
            stats.frames += 1;
            stats.render += time;
            stats.render_max = stats.render_max.max(time);
        });
    }

    /// Führt die nächste Aktion aus; liefert die Wartezeit bis zur übernächsten.
    fn step(&self) -> Option<Duration> {
        let action = self.actions.borrow_mut().pop_front()?;
        let window = &self.window;
        match action {
            Action::Wait(ms) => return Some(Duration::from_millis(ms)),
            Action::Move(x, y) => self.dispatch(WindowEvent::PointerMoved { position: Self::position(x, y) }),
            Action::Click(x, y, button) => {
                let position = Self::position(x, y);
                self.dispatch(WindowEvent::PointerMoved { position });
                self.dispatch(WindowEvent::PointerPressed { position, button });
                self.dispatch(WindowEvent::PointerReleased { position, button });
            }
            Action::DoubleClick(x, y) => {
                let position = Self::position(x, y);
                let button = PointerEventButton::Left;
                self.dispatch(WindowEvent::PointerMoved { position });
                for _ in 0..2 {
                    self.dispatch(WindowEvent::PointerPressed { position, button });
                    self.dispatch(WindowEvent::PointerReleased { position, button });
                }
            }
            Action::Press(x, y) => {
                let position = Self::position(x, y);
                self.dispatch(WindowEvent::PointerMoved { position });
                self.dispatch(WindowEvent::PointerPressed { position, button: PointerEventButton::Left });
            }
            Action::Release(x, y) => {
                let position = Self::position(x, y);
                self.dispatch(WindowEvent::PointerMoved { position });
                self.dispatch(WindowEvent::PointerReleased { position, button: PointerEventButton::Left });
            }
            Action::Drag(x1, y1, x2, y2) => {
                let button = PointerEventButton::Left;
                self.dispatch(WindowEvent::PointerMoved { position: Self::position(x1, y1) });
                self.dispatch(WindowEvent::PointerPressed { position: Self::position(x1, y1), button });
                for step in 1..=12 {
                    let t = step as f32 / 12.0;
                    let position = Self::position(x1 + (x2 - x1) * t, y1 + (y2 - y1) * t);
                    self.dispatch(WindowEvent::PointerMoved { position });
                }
                self.dispatch(WindowEvent::PointerReleased { position: Self::position(x2, y2), button });
            }
            Action::Scroll(x, y, dy) => {
                let position = Self::position(x, y);
                self.dispatch(WindowEvent::PointerMoved { position });
                self.dispatch(WindowEvent::PointerScrolled { position, delta_x: 0.0, delta_y: dy });
            }
            Action::Key(text, modifier) => {
                if let Some(modifier) = modifier {
                    self.dispatch(WindowEvent::KeyPressed { text: modifier.into() });
                }
                self.dispatch(WindowEvent::KeyPressed { text: text.clone() });
                self.dispatch(WindowEvent::KeyReleased { text });
                if let Some(modifier) = modifier {
                    self.dispatch(WindowEvent::KeyReleased { text: modifier.into() });
                }
            }
            Action::Hold(modifier, down) => {
                let text: SharedString = modifier.into();
                self.dispatch(if down {
                    WindowEvent::KeyPressed { text }
                } else {
                    WindowEvent::KeyReleased { text }
                });
            }
            Action::Type(text) => {
                for character in text.chars() {
                    let text: SharedString = character.to_string().into();
                    self.dispatch(WindowEvent::KeyPressed { text: text.clone() });
                    self.dispatch(WindowEvent::KeyReleased { text });
                }
            }
            Action::Resize(width, height) => {
                self.size.set((width, height));
                window.set_size(PhysicalSize::new(width, height));
            }
            Action::Shot(path) => {
                self.render();
                match window.take_snapshot() {
                    Ok(buffer) => {
                        let saved = image::RgbaImage::from_raw(
                            buffer.width(),
                            buffer.height(),
                            buffer.as_bytes().to_vec(),
                        )
                        .map(|image| image.save(&path));
                        match saved {
                            Some(Ok(())) => println!("[harness] Screenshot: {}", path.display()),
                            Some(Err(error)) => eprintln!("[harness] Screenshot fehlgeschlagen: {error}"),
                            None => eprintln!("[harness] Screenshot: ungültiger Puffer"),
                        }
                    }
                    Err(error) => eprintln!("[harness] Snapshot fehlgeschlagen: {error}"),
                }
            }
            Action::Log(text) => println!("[harness] {text}"),
            Action::Stat(name) => {
                self.stats.borrow().print(&name);
                self.stats.replace(Stats::new());
                return Some(Duration::ZERO);
            }
            Action::Quit => {
                self.actions.borrow_mut().clear();
                return None;
            }
        }
        Some(Duration::from_millis(40))
    }
}

impl Platform for HarnessPlatform {
    fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, PlatformError> {
        let (width, height) = self.size.get();
        self.window.set_size(PhysicalSize::new(width, height));
        Ok(self.window.clone())
    }

    fn duration_since_start(&self) -> Duration {
        self.start.elapsed()
    }

    fn new_event_loop_proxy(&self) -> Option<Box<dyn EventLoopProxy>> {
        Some(Box::new(Proxy(self.queue.clone())))
    }

    fn run_event_loop(&self) -> Result<(), PlatformError> {
        let mut next_action = Instant::now() + Duration::from_millis(300);
        let deadline = Instant::now() + Duration::from_secs(600);
        loop {
            let round = Instant::now();
            slint::platform::update_timers_and_animations();

            let jobs: Vec<_> = {
                let (lock, _) = &*self.queue;
                let mut guard = lock.lock().map_err(|_| PlatformError::Other("Queue vergiftet".into()))?;
                if guard.1 {
                    return Ok(());
                }
                guard.0.drain(..).collect()
            };
            for job in jobs {
                job();
            }
            self.stats.borrow_mut().add_work(round.elapsed());

            if Instant::now() >= next_action {
                match self.step() {
                    Some(delay) => next_action = Instant::now() + delay,
                    None => {
                        println!("[harness] Skript beendet");
                        return Ok(());
                    }
                }
            }
            if Instant::now() > deadline {
                eprintln!("[harness] Zeitlimit erreicht");
                return Ok(());
            }

            self.render();

            let mut wait = next_action.saturating_duration_since(Instant::now()).min(Duration::from_millis(16));
            if let Some(timer) = slint::platform::duration_until_next_timer_update() {
                wait = wait.min(timer);
            }
            let (lock, condvar) = &*self.queue;
            if let Ok(guard) = lock.lock() {
                if guard.0.is_empty() && !guard.1 {
                    let _ = condvar.wait_timeout(guard, wait);
                }
            }
        }
    }
}

/// Aktiviert den Harness, wenn `MS_HARNESS` gesetzt ist.
pub fn install_from_env() {
    let Some(script_path) = std::env::var_os("MS_HARNESS").map(PathBuf::from) else {
        return;
    };
    let text = match std::fs::read_to_string(&script_path) {
        Ok(text) => text,
        Err(error) => {
            eprintln!("[harness] Skript {} nicht lesbar: {error}", script_path.display());
            std::process::exit(2);
        }
    };
    let base = script_path.parent().map(Path::to_path_buf).unwrap_or_default();
    let actions = match parse_script(&text, &base) {
        Ok(actions) => actions,
        Err(error) => {
            eprintln!("[harness] {error}");
            std::process::exit(2);
        }
    };
    let size = std::env::var("MS_HARNESS_SIZE")
        .ok()
        .and_then(|value| {
            let (w, h) = value.split_once('x')?;
            Some((w.parse().ok()?, h.parse().ok()?))
        })
        .unwrap_or((1440, 900));

    let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    if let Some(scale) = std::env::var("MS_HARNESS_SCALE").ok().and_then(|value| value.parse::<f32>().ok()) {
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: scale });
    }
    let platform = HarnessPlatform {
        window,
        start: Instant::now(),
        queue: Arc::new((Mutex::new((VecDeque::new(), false)), Condvar::new())),
        actions: RefCell::new(actions.into()),
        size: Cell::new(size),
        stats: RefCell::new(Stats::new()),
    };
    if let Err(error) = slint::platform::set_platform(Box::new(platform)) {
        eprintln!("[harness] Plattform konnte nicht gesetzt werden: {error}");
        std::process::exit(2);
    }
    println!("[harness] aktiv, Fenster {}x{}", size.0, size.1);
}
