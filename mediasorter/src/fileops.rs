//! File operations (move, copy, trash, rename) and automatic sorting.
//!
//! Principles:
//! - Nothing is **ever overwritten silently**: without [`Conflict::Overwrite`] targets are
//!   created exclusively and free of races (hard link or `create_new`), not just checked before.
//! - Moving works across file systems/drives: `rename`/`hard_link` fails
//!   with `EXDEV` or `ERROR_NOT_SAME_DEVICE` → copy, `fsync`, check of the size, and only then
//!   the source is deleted. If deleting fails, the copy is removed again.
//! - XMP sidecars (`IMG.xmp` and `IMG.JPG.xmp`) go along. An `IMG.xmp` shared by `IMG.JPG`
//!   and `IMG.CR2` is copied as long as a sibling is still in the source.
//! - Errors are collected per file ([`FileOpReport`]); a failed file does not stop
//!   the rest. `Err` only comes when the whole operation is impossible (e.g. the target folder
//!   cannot be created).

use std::{
    collections::{HashMap, HashSet},
    ffi::OsString,
    fs::{self, File, FileTimes, OpenOptions},
    io,
    path::{Component, Path, PathBuf},
    sync::atomic::{AtomicBool, AtomicU64, Ordering},
};

use anyhow::{bail, Context, Result};
use chrono::{Datelike, NaiveDateTime};

/// What to do when a file of the same name already is at the target.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Conflict {
    /// Do not transfer the file (ends up in [`FileOpReport::skipped`]).
    Skip,
    /// Choose a free name: `name (2).jpg`, `name (3).jpg`, …
    #[default]
    Rename,
    /// Replace the existing target. Targets that only came into being in the **same** operation
    /// are never overwritten (then like `Rename`), so that e.g. two `IMG_0001.JPG` from
    /// different folders do not destroy each other.
    Overwrite,
}

/// Kind of transfer for [`transfer`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransferMode {
    Move,
    Copy,
}

/// Result of [`move_files`], [`copy_files`], [`execute_plan`] and [`transfer`].
#[derive(Clone, Debug, Default, PartialEq)]
pub struct FileOpReport {
    /// Media files transferred successfully as (old, new). For the catalog (`rename_path`).
    pub done: Vec<(PathBuf, PathBuf)>,
    /// XMP sidecars transferred along as (old, new). When moving a shared sidecar
    /// (`IMG.xmp` of `IMG.JPG` + `IMG.CR2`) the old file may still exist (copied).
    pub sidecars: Vec<(PathBuf, PathBuf)>,
    /// Not transferred on purpose (conflict with `Skip`, already at the target, cancelled) + reason.
    pub skipped: Vec<(PathBuf, String)>,
    /// Failed + German error message. The source file is unchanged in this case.
    /// May also contain sidecars whose media file itself was transferred successfully.
    pub failed: Vec<(PathBuf, String)>,
    /// Media files that were at the target before and were replaced by [`Conflict::Overwrite`]. The catalog
    /// must remove their entries before it runs `rename_path(old, new)` for `done`.
    pub overwritten: Vec<PathBuf>,
    /// `true` if it was ended early through the cancel flag.
    pub cancelled: bool,
}

impl FileOpReport {
    /// Everything done, nothing skipped or failed.
    pub fn is_complete(&self) -> bool {
        self.skipped.is_empty() && self.failed.is_empty() && !self.cancelled
    }
}

/// Result of [`trash_files`].
#[derive(Clone, Debug, Default, PartialEq)]
pub struct TrashReport {
    /// Media files moved to the trash.
    pub trashed: Vec<PathBuf>,
    /// This many of them are deleted for good because their drive has no trash.
    pub forever: usize,
    /// Sidecars removed along with it.
    pub sidecars: Vec<PathBuf>,
    pub failed: Vec<(PathBuf, String)>,
}

/// Plan for the automatic sorting: (old, new) and files not to be moved with the reason.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct SortPlan {
    pub moves: Vec<(PathBuf, PathBuf)>,
    pub skipped: Vec<(PathBuf, String)>,
}

/// Input for [`plan_auto_sort_items`] (the tuple of [`plan_auto_sort`] plus the camera).
#[derive(Clone, Debug, Default, PartialEq)]
pub struct SortItem {
    pub path: PathBuf,
    pub taken: Option<NaiveDateTime>,
    pub place: Option<String>,
    pub camera: Option<String>,
}

/// Folder for media without a date.
pub const NO_DATE_FOLDER: &str = "Ohne Datum";
/// Reason for files that the sorting plan leaves out because there is nothing to do.
pub const ALREADY_THERE: &str = "Liegt bereits am Ziel";
/// Folder name if `{ort}` makes up a folder alone and no place is known.
pub const NO_PLACE_FOLDER: &str = "Ohne Ort";
/// Folder name if `{kamera}` makes up a folder alone and no camera is known.
pub const NO_CAMERA_FOLDER: &str = "Unbekannte Kamera";
/// Suggestion for the template: `2023/2023-07 Juli`.
pub const DEFAULT_TEMPLATE: &str = "{jahr}/{jahr}-{monat} {monatsname}";

pub const MONTH_NAMES: [&str; 12] = [
    "Januar",
    "Februar",
    "März",
    "April",
    "Mai",
    "Juni",
    "Juli",
    "August",
    "September",
    "Oktober",
    "November",
    "Dezember",
];

const MAX_NAME_BYTES: usize = 255;
const MAX_RENAME_ATTEMPTS: u32 = 10_000;

// ---------------------------------------------------------------------------------------------
// Public operations
// ---------------------------------------------------------------------------------------------

/// Moves `files` to `target_dir` (is created). Files that already are there are
/// skipped. Progress: `progress(done, total)`, first with `(0, total)`.
pub fn move_files(
    files: &[PathBuf],
    target_dir: &Path,
    conflict: Conflict,
    progress: &mut dyn FnMut(usize, usize),
) -> Result<FileOpReport> {
    files_to_dir(files, target_dir, TransferMode::Move, conflict, progress)
}

/// Copies `files` to `target_dir` (is created), including sidecars. Time of change and
/// permissions are kept.
pub fn copy_files(
    files: &[PathBuf],
    target_dir: &Path,
    conflict: Conflict,
    progress: &mut dyn FnMut(usize, usize),
) -> Result<FileOpReport> {
    files_to_dir(files, target_dir, TransferMode::Copy, conflict, progress)
}

/// Carries out an automatic sorting plan (moving, target folders are created).
/// `plan.skipped` is not taken over into the report.
pub fn execute_plan(
    plan: &SortPlan,
    conflict: Conflict,
    progress: &mut dyn FnMut(usize, usize),
) -> Result<FileOpReport> {
    let never = AtomicBool::new(false);
    Ok(transfer(
        &plan.moves,
        TransferMode::Move,
        conflict,
        &never,
        progress,
    ))
}

/// General transfer with a cancel flag: every job is (source, full target path).
/// Missing target folders are created. After cancelling, the remaining jobs end up in
/// `skipped` with the reason "Abgebrochen".
pub fn transfer(
    jobs: &[(PathBuf, PathBuf)],
    mode: TransferMode,
    conflict: Conflict,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(usize, usize),
) -> FileOpReport {
    let mut report = FileOpReport::default();
    let mut batch = Batch::default();
    let total = jobs.len();
    progress(0, total);
    for (index, (source, dest)) in jobs.iter().enumerate() {
        if cancel.load(Ordering::Relaxed) {
            report.cancelled = true;
            for (rest, _) in &jobs[index..] {
                report
                    .skipped
                    .push((rest.clone(), "Abgebrochen".to_owned()));
            }
            break;
        }
        transfer_one(source, dest, mode, conflict, &mut batch, &mut report);
        progress(index + 1, total);
    }
    report
}

/// Drive without a trash: Windows has none for network drives, USB sticks and memory cards.
/// (Linux creates its own on every drive.)
pub fn without_trash(path: &Path) -> bool {
    use std::path::{Component, Prefix};
    const DRIVE_REMOVABLE: u32 = 2;
    const DRIVE_REMOTE: u32 = 4;
    // To try it out without a real network drive
    if std::env::var_os("MS_HARNESS").is_some() {
        if let Some(dir) = std::env::var_os("MS_HARNESS_NO_TRASH") {
            return path.starts_with(dir);
        }
    }
    let Some(Component::Prefix(prefix)) = path.components().next() else { return false };
    match prefix.kind() {
        Prefix::UNC(..) | Prefix::VerbatimUNC(..) => true,
        Prefix::Disk(letter) | Prefix::VerbatimDisk(letter) => {
            matches!(drive_type(letter), DRIVE_REMOVABLE | DRIVE_REMOTE)
        }
        _ => false,
    }
}

#[cfg(windows)]
fn drive_type(letter: u8) -> u32 {
    #[link(name = "kernel32")]
    extern "system" {
        fn GetDriveTypeW(root: *const u16) -> u32;
    }
    let root = [u16::from(letter), u16::from(b':'), u16::from(b'\\'), 0];
    // SAFETY: `root` ends with 0 and lives longer than the call.
    unsafe { GetDriveTypeW(root.as_ptr()) }
}

#[cfg(not(windows))]
fn drive_type(_letter: u8) -> u32 {
    0
}

/// Moves files and their sidecars to the system trash. An `IMG.xmp` shared by siblings
/// stays as long as a file `IMG.*` still exists.
/// `forever`: it was already asked whether files without a trash ([`without_trash`]) should be deleted for good.
/// Otherwise Windows asks for every single one itself.
pub fn trash_files(files: &[PathBuf], forever: bool) -> Result<TrashReport> {
    remove_files(files, |path| forever && without_trash(path))
}

fn remove_files(files: &[PathBuf], forever: impl Fn(&Path) -> bool) -> Result<TrashReport> {
    let remove = |path: &Path| {
        if forever(path) {
            fs::remove_file(path).map_err(|error| describe_io(&error))
        } else {
            trash::delete(path).map_err(|error| format!("Papierkorb fehlgeschlagen: {error}"))
        }
    };
    let mut report = TrashReport::default();
    let mut siblings = SiblingIndex::default();
    for file in files {
        match fs::symlink_metadata(file) {
            Ok(meta) if meta.is_dir() => {
                report.failed.push((
                    file.clone(),
                    "Ordner können hier nicht gelöscht werden.".to_owned(),
                ));
                continue;
            }
            Ok(_) => {}
            Err(error) => {
                report.failed.push((file.clone(), describe_io(&error)));
                continue;
            }
        }
        let sidecars = find_sidecars(file);
        if let Err(error) = remove(file) {
            report.failed.push((file.clone(), error));
            continue;
        }
        report.trashed.push(file.clone());
        report.forever += usize::from(forever(file));
        siblings.removed(file);
        for sidecar in sidecars {
            if sidecar.kind == SidecarKind::Stem && siblings.has_other(file) {
                continue;
            }
            match remove(&sidecar.path) {
                Ok(()) => report.sidecars.push(sidecar.path),
                Err(error) => report.failed.push((sidecar.path, error)),
            }
        }
    }
    Ok(report)
}

/// Renames a file in the same folder and returns the new path. Sidecars are
/// renamed along; if something fails, everything is rolled back.
///
/// The name is checked with [`validate_file_name`] (leading/trailing spaces are
/// removed). If `new_name` does not end in the previous extension (ignoring case),
/// it is appended: `"Urlaub"` for `IMG_1.JPG` → `Urlaub.JPG`. Changing only the
/// case works on Windows too.
pub fn rename_file(file: &Path, new_name: &str) -> Result<PathBuf> {
    let new_name = new_name.trim();
    validate_file_name(new_name)?;
    let meta = fs::metadata(file)
        .map_err(|error| anyhow::anyhow!("„{}“: {}", file.display(), describe_io(&error)))?;
    if !meta.is_file() {
        bail!("„{}“ ist keine Datei.", file.display());
    }
    let final_name = name_with_extension(new_name, file);
    validate_file_name(&final_name)?;
    let parent = file.parent().unwrap_or(Path::new(""));
    let dest = parent.join(&final_name);
    if dest == file {
        return Ok(dest);
    }

    // On drives that do not tell upper from lower case (memory card), "a.jpg" → "A.jpg" already "exists".
    let case_only = path_exists(&dest)
        && (same_file(file, &dest) || target_key(file) == target_key(&dest) && one_file(file, &dest));
    if path_exists(&dest) && !case_only {
        bail!("Eine Datei namens „{final_name}“ existiert bereits.");
    }
    let sidecars = find_sidecars(file);
    for sidecar in &sidecars {
        let sidecar_dest = sidecar.dest_for(&dest);
        if path_exists(&sidecar_dest) && !one_file(&sidecar.path, &sidecar_dest) {
            bail!(
                "Die Begleitdatei „{}“ existiert bereits.",
                sidecar_dest
                    .file_name()
                    .unwrap_or_default()
                    .to_string_lossy()
            );
        }
    }

    // (from, to, was a copy) for rolling back.
    let mut done: Vec<(PathBuf, PathBuf, bool)> = Vec::new();
    let main = if case_only {
        rename_case(file, &dest)
    } else {
        move_no_clobber(file, &dest)
    };
    main.map_err(|error| anyhow::anyhow!("Umbenennen fehlgeschlagen: {}", describe_io(&error)))?;
    done.push((file.to_path_buf(), dest.clone(), false));

    for sidecar in &sidecars {
        let sidecar_dest = sidecar.dest_for(&dest);
        let shared = sidecar.kind == SidecarKind::Stem && has_other_stem_sibling(file);
        let result = if one_file(&sidecar.path, &sidecar_dest) {
            rename_case(&sidecar.path, &sidecar_dest)
        } else if shared {
            copy_verified(&sidecar.path, &sidecar_dest, false)
        } else {
            move_no_clobber(&sidecar.path, &sidecar_dest)
        };
        match result {
            Ok(()) => done.push((sidecar.path.clone(), sidecar_dest, shared)),
            Err(error) => {
                for (from, to, was_copy) in done.into_iter().rev() {
                    if was_copy {
                        let _ = fs::remove_file(&to);
                    } else {
                        let _ = fs::rename(&to, &from);
                    }
                }
                bail!(
                    "Begleitdatei „{}“ konnte nicht umbenannt werden: {}",
                    sidecar
                        .path
                        .file_name()
                        .unwrap_or_default()
                        .to_string_lossy(),
                    describe_io(&error)
                );
            }
        }
    }
    Ok(dest)
}

/// Changes only the case. On memory cards Linux does nothing with `rename` when both names mean the
/// same file, and still reports success: hence a name in between.
fn rename_case(from: &Path, to: &Path) -> io::Result<()> {
    if cfg!(windows) || from == to {
        return fs::rename(from, to);
    }
    let temp = temp_path_for(to);
    fs::rename(from, &temp)?;
    fs::rename(&temp, to).inspect_err(|_| {
        let _ = fs::rename(&temp, from);
    })
}

// ---------------------------------------------------------------------------------------------
// Checking and cleaning names
// ---------------------------------------------------------------------------------------------

/// Checks whether a file name (without a path) is valid on Windows **and** Linux.
/// Error messages are German and meant for the UI.
pub fn validate_file_name(name: &str) -> Result<()> {
    if name.trim().is_empty() {
        bail!("Der Name darf nicht leer sein.");
    }
    if name == "." || name == ".." {
        bail!("„{name}“ ist kein gültiger Dateiname.");
    }
    if name.chars().any(is_forbidden_char) {
        bail!("Der Name darf keines der Zeichen < > : \" / \\ | ? * und keine Steuerzeichen enthalten.");
    }
    if name.ends_with('.') || name.ends_with(' ') {
        bail!("Der Name darf nicht mit einem Punkt oder Leerzeichen enden.");
    }
    if is_reserved_name(name) {
        bail!("„{name}“ ist unter Windows ein reservierter Name.");
    }
    if name.len() > MAX_NAME_BYTES {
        bail!("Der Name ist zu lang (höchstens {MAX_NAME_BYTES} Bytes).");
    }
    Ok(())
}

/// Turns any text into a file/folder name that is valid on Windows and Linux:
/// `: / \` → `-`, `< > " | ? *` → `_`, control characters removed, white space merged,
/// dots/spaces at the end removed, `_` added to reserved names (`CON`, `COM1`, …),
/// length limited to 255 bytes. May return an empty string.
pub fn sanitize_component(name: &str) -> String {
    let mut cleaned = String::with_capacity(name.len());
    for ch in name.chars() {
        match ch {
            ':' | '/' | '\\' => cleaned.push('-'),
            '<' | '>' | '"' | '|' | '?' | '*' => cleaned.push('_'),
            c if c.is_control() && !c.is_whitespace() => {}
            c if c.is_whitespace() => cleaned.push(' '),
            c => cleaned.push(c),
        }
    }
    let trim = |text: &str| text.trim_start().trim_end_matches(['.', ' ']).to_owned();
    let mut cleaned = trim(&collapse_spaces(&cleaned));
    if is_reserved_name(&cleaned) {
        cleaned = match cleaned.find('.') {
            Some(dot) => format!("{}_{}", &cleaned[..dot], &cleaned[dot..]),
            None => format!("{cleaned}_"),
        };
    }
    if cleaned.len() > MAX_NAME_BYTES {
        let mut end = MAX_NAME_BYTES;
        while !cleaned.is_char_boundary(end) {
            end -= 1;
        }
        cleaned.truncate(end);
        cleaned = trim(&cleaned);
    }
    cleaned
}

fn is_forbidden_char(ch: char) -> bool {
    matches!(ch, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*') || ch.is_control()
}

/// Device names reserved by Windows, also with an extension (`con.txt`) and superscript digits.
fn is_reserved_name(name: &str) -> bool {
    let base = name
        .split('.')
        .next()
        .unwrap_or("")
        .trim_end()
        .to_ascii_uppercase();
    match base.as_str() {
        "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$" => true,
        _ => {
            let mut chars = base.chars();
            let prefix: String = chars.by_ref().take(3).collect();
            let rest: Vec<char> = chars.collect();
            (prefix == "COM" || prefix == "LPT")
                && rest.len() == 1
                && matches!(rest[0], '0'..='9' | '¹' | '²' | '³')
        }
    }
}

fn collapse_spaces(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut last_space = false;
    for ch in text.chars() {
        if ch == ' ' {
            if !last_space {
                out.push(' ');
            }
            last_space = true;
        } else {
            out.push(ch);
            last_space = false;
        }
    }
    out
}

/// Appends the extension of `original` if `name` does not have it yet.
fn name_with_extension(name: &str, original: &Path) -> String {
    let Some(ext) = original.extension().and_then(|ext| ext.to_str()) else {
        return name.to_owned();
    };
    let has_ext = Path::new(name)
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case(ext));
    if has_ext {
        name.to_owned()
    } else {
        format!("{name}.{ext}")
    }
}

/// Combines maker and model into a camera name without doubling
/// (`"Canon"` + `"Canon EOS 5D"` → `"Canon EOS 5D"`), e.g. for `{kamera}`.
pub fn camera_label(make: Option<&str>, model: Option<&str>) -> Option<String> {
    let make = make.map(str::trim).filter(|s| !s.is_empty());
    let model = model.map(str::trim).filter(|s| !s.is_empty());
    match (make, model) {
        (Some(make), Some(model)) => {
            let first = make
                .split_whitespace()
                .next()
                .unwrap_or(make)
                .to_lowercase();
            if model.to_lowercase().starts_with(&first) {
                Some(model.to_owned())
            } else {
                Some(format!("{make} {model}"))
            }
        }
        (Some(only), None) | (None, Some(only)) => Some(only.to_owned()),
        (None, None) => None,
    }
}

// ---------------------------------------------------------------------------------------------
// Automatic sorting
// ---------------------------------------------------------------------------------------------

/// Plans the automatic sorting into `target_root/<template>/<file name>`. Pure (no file access).
/// Tuple: (path, time taken, place). For `{kamera}` see [`plan_auto_sort_items`].
pub fn plan_auto_sort(
    items: &[(PathBuf, Option<NaiveDateTime>, Option<String>)],
    target_root: &Path,
    template: &str,
) -> SortPlan {
    let items: Vec<SortItem> = items
        .iter()
        .map(|(path, taken, place)| SortItem {
            path: path.clone(),
            taken: *taken,
            place: place.clone(),
            camera: None,
        })
        .collect();
    plan_auto_sort_items(&items, target_root, template)
}

/// Like [`plan_auto_sort`], with the camera. Placeholders (ignoring case, English
/// aliases in brackets): `{jahr}` (year), `{monat}` 01–12 (month), `{monatsname}` Januar…
/// (monthname), `{tag}` 01–31 (day), `{ort}` (place), `{kamera}` (camera). `/` or `\` separate
/// levels of folders. Unknown `{…}` stay as they are.
///
/// - Without a date every level with a date placeholder becomes "Ohne Datum" (equal levels that
///   follow each other are merged): `{jahr}/{jahr}-{monat}` → `Ohne Datum`.
/// - A missing place/camera is filled in as empty (leftover separators removed); if the level stays
///   empty, it is called "Ohne Ort" or "Unbekannte Kamera".
/// - Levels are cleaned with [`sanitize_component`]; `..` cannot lead out of `target_root`.
/// - Files that already are at the target end up in `skipped`. Equal targets within the plan
///   (ignoring case) get `name (2).jpg`.
pub fn plan_auto_sort_items(items: &[SortItem], target_root: &Path, template: &str) -> SortPlan {
    let mut plan = SortPlan::default();
    let mut used: HashSet<String> = HashSet::new();
    // Last counter per original target: many equal names stay linear instead of quadratic.
    let mut last_attempt: HashMap<String, u32> = HashMap::new();
    let mut pending: Vec<(PathBuf, PathBuf)> = Vec::new();

    for item in items {
        let Some(name) = item.path.file_name() else {
            plan.skipped
                .push((item.path.clone(), "Ungültiger Pfad".to_owned()));
            continue;
        };
        let folder = render_template(
            template,
            item.taken,
            item.place.as_deref(),
            item.camera.as_deref(),
        );
        let target = target_root.join(folder).join(name);
        if same_path_lexical(&item.path, &target) {
            used.insert(target_key(&target));
            plan.skipped
                .push((item.path.clone(), ALREADY_THERE.to_owned()));
        } else {
            pending.push((item.path.clone(), target));
        }
    }

    for (source, target) in pending {
        let mut candidate = target.clone();
        let base_key = target_key(&target);
        let mut attempt = last_attempt.get(&base_key).copied().unwrap_or(0);
        if attempt > 0 {
            candidate = next_free_name(&target, attempt);
        }
        while used.contains(&target_key(&candidate)) && attempt < MAX_RENAME_ATTEMPTS {
            attempt += 1;
            candidate = next_free_name(&target, attempt);
        }
        used.insert(target_key(&candidate));
        last_attempt.insert(base_key, attempt);
        plan.moves.push((source, candidate));
    }
    plan
}

/// Renders the folder template to a relative path (see [`plan_auto_sort_items`]).
pub fn render_template(
    template: &str,
    taken: Option<NaiveDateTime>,
    place: Option<&str>,
    camera: Option<&str>,
) -> PathBuf {
    let mut out = PathBuf::new();
    let mut last: Option<String> = None;
    for segment in template.split(['/', '\\']) {
        let component = sanitize_component(&render_segment(segment, taken, place, camera));
        let repeated_no_date =
            component == NO_DATE_FOLDER && last.as_deref() == Some(NO_DATE_FOLDER);
        if component.is_empty() || repeated_no_date {
            continue;
        }
        out.push(&component);
        last = Some(component);
    }
    out
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Placeholder {
    Year,
    Month,
    MonthName,
    Day,
    Place,
    Camera,
}

impl Placeholder {
    fn parse(name: &str) -> Option<Self> {
        Some(match name.trim().to_lowercase().as_str() {
            "jahr" | "year" => Self::Year,
            "monat" | "month" => Self::Month,
            "monatsname" | "monthname" => Self::MonthName,
            "tag" | "day" => Self::Day,
            "ort" | "place" => Self::Place,
            "kamera" | "camera" => Self::Camera,
            _ => return None,
        })
    }

    fn is_date(self) -> bool {
        matches!(self, Self::Year | Self::Month | Self::MonthName | Self::Day)
    }
}

enum Token<'a> {
    Text(&'a str),
    Field(Placeholder),
}

fn tokenize(segment: &str) -> Vec<Token<'_>> {
    let mut tokens = Vec::new();
    let mut rest = segment;
    while let Some(open) = rest.find('{') {
        let Some(close) = rest[open..].find('}').map(|c| open + c) else {
            break;
        };
        match Placeholder::parse(&rest[open + 1..close]) {
            Some(field) => {
                if open > 0 {
                    tokens.push(Token::Text(&rest[..open]));
                }
                tokens.push(Token::Field(field));
            }
            None => tokens.push(Token::Text(&rest[..=close])),
        }
        rest = &rest[close + 1..];
    }
    if !rest.is_empty() {
        tokens.push(Token::Text(rest));
    }
    tokens
}

fn render_segment(
    segment: &str,
    taken: Option<NaiveDateTime>,
    place: Option<&str>,
    camera: Option<&str>,
) -> String {
    let tokens = tokenize(segment);
    let has_field = |pred: &dyn Fn(Placeholder) -> bool| {
        tokens
            .iter()
            .any(|t| matches!(t, Token::Field(f) if pred(*f)))
    };
    if taken.is_none() && has_field(&Placeholder::is_date) {
        return NO_DATE_FOLDER.to_owned();
    }
    let place = place.map(str::trim).filter(|s| !s.is_empty());
    let camera = camera.map(str::trim).filter(|s| !s.is_empty());
    let mut missing_value = false;
    let mut out = String::new();
    for token in &tokens {
        match token {
            Token::Text(text) => out.push_str(text),
            Token::Field(field) => {
                let value = match (field, taken) {
                    (Placeholder::Year, Some(t)) => format!("{:04}", t.year()),
                    (Placeholder::Month, Some(t)) => format!("{:02}", t.month()),
                    (Placeholder::MonthName, Some(t)) => {
                        MONTH_NAMES[t.month0() as usize].to_owned()
                    }
                    (Placeholder::Day, Some(t)) => format!("{:02}", t.day()),
                    (Placeholder::Place, _) => place.map(sanitize_component).unwrap_or_default(),
                    (Placeholder::Camera, _) => camera.map(sanitize_component).unwrap_or_default(),
                    (_, None) => String::new(),
                };
                missing_value |= value.is_empty();
                out.push_str(&value);
            }
        }
    }
    let mut out = collapse_spaces(&out);
    if missing_value {
        // Remove leftover separators like in "2023 - ".
        out = out
            .trim_matches(|c: char| matches!(c, ' ' | '-' | '_' | ',' | '.'))
            .to_owned();
        out = out.replace(" - - ", " - ");
    }
    if sanitize_component(&out).is_empty() {
        if has_field(&|f| f == Placeholder::Place) {
            return NO_PLACE_FOLDER.to_owned();
        }
        if has_field(&|f| f == Placeholder::Camera) {
            return NO_CAMERA_FOLDER.to_owned();
        }
    }
    out
}

fn target_key(path: &Path) -> String {
    path.to_string_lossy().to_lowercase()
}

/// Lexical comparison of paths (components); ignoring case on Windows.
fn same_path_lexical(a: &Path, b: &Path) -> bool {
    let norm = |p: &Path| -> Vec<String> {
        p.components()
            .filter(|c| !matches!(c, Component::CurDir))
            .map(|c| {
                let s = c.as_os_str().to_string_lossy().into_owned();
                if cfg!(windows) {
                    s.to_lowercase()
                } else {
                    s
                }
            })
            .collect()
    };
    norm(a) == norm(b)
}

// ---------------------------------------------------------------------------------------------
// Core: transferring one file
// ---------------------------------------------------------------------------------------------

#[derive(Default)]
struct Batch {
    /// Targets made in this operation (never overwritten), as [`target_key`]: Windows, memory cards and
    /// many network drives take `IMG_1.JPG` and `img_1.jpg` for the same file.
    created: HashSet<String>,
    /// Sidecars already transferred: source → target (for a shared `IMG.xmp`).
    sidecar_targets: HashMap<PathBuf, PathBuf>,
    /// Cached folder contents for the search for siblings.
    siblings: SiblingIndex,
}

fn files_to_dir(
    files: &[PathBuf],
    target_dir: &Path,
    mode: TransferMode,
    conflict: Conflict,
    progress: &mut dyn FnMut(usize, usize),
) -> Result<FileOpReport> {
    if path_exists(target_dir) && !target_dir.is_dir() {
        bail!("Das Ziel „{}“ ist kein Ordner.", target_dir.display());
    }
    fs::create_dir_all(target_dir).with_context(|| {
        format!(
            "Zielordner „{}“ konnte nicht angelegt werden",
            target_dir.display()
        )
    })?;
    let mut jobs = Vec::with_capacity(files.len());
    let mut invalid = Vec::new();
    for file in files {
        match file.file_name() {
            Some(name) => jobs.push((file.clone(), target_dir.join(name))),
            None => invalid.push((file.clone(), "Ungültiger Pfad".to_owned())),
        }
    }
    let never = AtomicBool::new(false);
    let offset = invalid.len();
    let total = files.len();
    let mut report = transfer(&jobs, mode, conflict, &never, &mut |done, _| {
        progress(done + offset, total)
    });
    report.failed.extend(invalid);
    Ok(report)
}

fn transfer_one(
    source: &Path,
    dest: &Path,
    mode: TransferMode,
    conflict: Conflict,
    batch: &mut Batch,
    report: &mut FileOpReport,
) {
    let fail = |report: &mut FileOpReport, message: String| {
        report.failed.push((source.to_path_buf(), message))
    };
    if batch.sidecar_targets.contains_key(source) {
        // Sidecar that was selected explicitly and already transferred with its picture
        // (is in `report.sidecars`) – do not copy it twice, not an error.
        return;
    }
    match fs::metadata(source) {
        Ok(meta) if !meta.is_file() => return fail(report, "Keine Datei".to_owned()),
        Ok(_) => {}
        Err(error) => return fail(report, describe_io(&error)),
    }
    if let Some(parent) = dest.parent().filter(|p| !p.as_os_str().is_empty()) {
        if let Err(error) = fs::create_dir_all(parent) {
            return fail(
                report,
                format!(
                    "Zielordner konnte nicht angelegt werden: {}",
                    describe_io(&error)
                ),
            );
        }
    }

    let identical = path_exists(dest) && one_file(source, dest);
    if identical && (mode == TransferMode::Move || conflict != Conflict::Rename) {
        let reason = if mode == TransferMode::Move {
            "Liegt bereits am Ziel"
        } else {
            "Quelle und Ziel sind identisch"
        };
        report
            .skipped
            .push((source.to_path_buf(), reason.to_owned()));
        return;
    }

    let sidecars = find_sidecars(source);
    let mut candidate = dest.to_path_buf();
    let mut attempt = 0u32;
    let (overwrite, replaced) = loop {
        let main_exists = path_exists(&candidate);
        let sidecar_blockers = sidecar_blockers(&sidecars, &candidate, batch);
        let blocked = main_exists || !sidecar_blockers.is_empty();
        // Only existing *files* that did not come into being in this operation are
        // replaced – this goes for the media file and for every sidecar target.
        let replaceable = |path: &Path| !batch.created.contains(&target_key(path)) && !is_dir(path);
        let overwrite = blocked
            && conflict == Conflict::Overwrite
            && (!main_exists || replaceable(&candidate))
            && sidecar_blockers.iter().all(|dest| replaceable(dest))
            && !one_file(source, &candidate);
        if blocked && !overwrite {
            if conflict == Conflict::Skip {
                report
                    .skipped
                    .push((source.to_path_buf(), "Ziel existiert bereits".to_owned()));
                return;
            }
            attempt += 1;
            if attempt > MAX_RENAME_ATTEMPTS {
                return fail(report, "Kein freier Dateiname gefunden".to_owned());
            }
            candidate = next_free_name(dest, attempt);
            continue;
        }
        match transfer_file(source, &candidate, mode, overwrite) {
            Ok(()) => break (overwrite, overwrite && main_exists),
            // Target came into being between the check and the creation → the next round treats it as a conflict.
            Err(error)
                if error.kind() == io::ErrorKind::AlreadyExists
                    && !overwrite
                    && path_exists(&candidate) =>
            {
                continue
            }
            Err(error) => return fail(report, describe_io(&error)),
        }
    };
    batch.created.insert(target_key(&candidate));
    if mode == TransferMode::Move {
        batch.siblings.removed(source);
    }
    batch.siblings.added(&candidate);
    if is_xmp(source) {
        // Sidecar selected explicitly: remember it, so that the picture does not transfer
        // it twice or see it as a conflict.
        batch
            .sidecar_targets
            .insert(source.to_path_buf(), candidate.clone());
    }
    if replaced {
        report.overwritten.push(candidate.clone());
    }
    report.done.push((source.to_path_buf(), candidate.clone()));

    for sidecar in sidecars {
        let sidecar_dest = sidecar.dest_for(&candidate);
        let shared = sidecar.kind == SidecarKind::Stem && batch.siblings.has_other(source);
        if batch.sidecar_targets.get(&sidecar.path) == Some(&sidecar_dest) {
            // Was already transferred with a sibling (IMG.JPG ↔ IMG.CR2).
            if mode == TransferMode::Move && !shared {
                if let Err(error) = fs::remove_file(&sidecar.path) {
                    report.failed.push((sidecar.path, describe_io(&error)));
                }
            }
            continue;
        }
        let sidecar_mode = if shared { TransferMode::Copy } else { mode };
        match transfer_file(&sidecar.path, &sidecar_dest, sidecar_mode, overwrite) {
            Ok(()) => {
                batch.created.insert(target_key(&sidecar_dest));
                batch
                    .sidecar_targets
                    .insert(sidecar.path.clone(), sidecar_dest.clone());
                report.sidecars.push((sidecar.path, sidecar_dest));
            }
            Err(error) => report.failed.push((
                sidecar.path,
                format!("Begleitdatei: {}", describe_io(&error)),
            )),
        }
    }
}

/// Sidecar targets for `candidate` that are already taken (and not by exactly this sidecar).
fn sidecar_blockers(sidecars: &[Sidecar], candidate: &Path, batch: &Batch) -> Vec<PathBuf> {
    sidecars
        .iter()
        .filter_map(|sidecar| {
            let dest = sidecar.dest_for(candidate);
            let blocked = path_exists(&dest)
                && batch.sidecar_targets.get(&sidecar.path) != Some(&dest)
                && !one_file(&sidecar.path, &dest);
            blocked.then_some(dest)
        })
        .collect()
}

fn is_dir(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok_and(|meta| meta.is_dir())
}

fn is_xmp(path: &Path) -> bool {
    path.extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("xmp"))
}

/// `name.jpg` → `name (n+1).jpg`; an existing ` (k)` is counted on. Names that are not UTF-8
/// (Linux) are kept byte for byte.
fn next_free_name(dest: &Path, attempt: u32) -> PathBuf {
    let stem = dest.file_stem().unwrap_or_default();
    let mut name = match stem.to_str() {
        Some(stem) => {
            let (base, start) = split_counter(stem);
            OsString::from(format!("{base} ({})", start + attempt))
        }
        None => {
            let mut name = stem.to_owned();
            name.push(format!(" ({})", 1 + attempt));
            name
        }
    };
    if let Some(ext) = dest.extension() {
        name.push(".");
        name.push(ext);
    }
    dest.with_file_name(name)
}

/// `"IMG (3)"` → `("IMG", 3)`, otherwise `(stem, 1)`.
fn split_counter(stem: &str) -> (&str, u32) {
    if let Some(inner) = stem.strip_suffix(')') {
        if let Some(open) = inner.rfind(" (") {
            let digits = &inner[open + 2..];
            if let Ok(n) = digits.parse::<u32>() {
                if n >= 1 && !digits.starts_with(['0', '+']) && n < u32::MAX / 2 {
                    return (&inner[..open], n);
                }
            }
        }
    }
    (stem, 1)
}

/// Transfers a single file. Without `overwrite` an existing target is never replaced
/// (error `AlreadyExists`).
fn transfer_file(
    source: &Path,
    dest: &Path,
    mode: TransferMode,
    overwrite: bool,
) -> io::Result<()> {
    match mode {
        TransferMode::Copy => copy_verified(source, dest, overwrite),
        TransferMode::Move if overwrite => match fs::rename(source, dest) {
            Err(error) if is_cross_device(&error) => move_by_copy(source, dest, true),
            other => other,
        },
        TransferMode::Move => move_no_clobber(source, dest),
    }
}

/// Moving without overwriting. Free of races with a hard link + deleting the source; where hard links
/// do not work (FAT/exFAT, some network drives) check + `rename`; a copy across devices.
fn move_no_clobber(source: &Path, dest: &Path) -> io::Result<()> {
    match fs::hard_link(source, dest) {
        Ok(()) => match fs::remove_file(source) {
            Ok(()) => return Ok(()),
            // e.g. write-protected on Windows: remove the link, rename normally below.
            Err(_) => fs::remove_file(dest)?,
        },
        Err(error) if error.kind() == io::ErrorKind::AlreadyExists => return Err(error),
        Err(error) if is_cross_device(&error) => return move_by_copy(source, dest, false),
        Err(_) => {}
    }
    if path_exists(dest) {
        return Err(io::Error::new(
            io::ErrorKind::AlreadyExists,
            "Ziel existiert bereits",
        ));
    }
    match fs::rename(source, dest) {
        Err(error) if is_cross_device(&error) => move_by_copy(source, dest, false),
        other => other,
    }
}

/// Copy + check, then delete the source. If the source cannot be deleted, the copy is
/// removed (no duplicate, no loss of data).
///
/// With `overwrite` the old target is first put aside (renamed) and only deleted when
/// the source is removed; on any error it is restored.
fn move_by_copy(source: &Path, dest: &Path, overwrite: bool) -> io::Result<()> {
    if !overwrite {
        copy_verified(source, dest, false)?;
        if let Err(error) = fs::remove_file(source) {
            let _ = fs::remove_file(dest);
            return Err(error);
        }
        return Ok(());
    }
    let temp = temp_path_for(dest);
    write_copy(source, &temp)?;
    let backup = temp_path_for(dest);
    let had_old = match fs::rename(dest, &backup) {
        Ok(()) => true,
        Err(error) if error.kind() == io::ErrorKind::NotFound => false,
        Err(error) => {
            let _ = fs::remove_file(&temp);
            return Err(error);
        }
    };
    let restore = || {
        if had_old {
            let _ = fs::rename(&backup, dest);
        }
    };
    if had_old && !path_exists(source) {
        // The old target was the source itself, only through another drive: deleting would hit the only copy.
        let _ = fs::remove_file(&temp);
        restore();
        return Err(io::Error::other("Quelle und Ziel sind dieselbe Datei"));
    }
    if let Err(error) = fs::rename(&temp, dest) {
        let _ = fs::remove_file(&temp);
        restore();
        return Err(error);
    }
    if let Err(error) = fs::remove_file(source) {
        if had_old {
            restore(); // replaces the new copy with the old target again
        } else {
            let _ = fs::remove_file(dest);
        }
        return Err(error);
    }
    if had_old {
        let _ = fs::remove_file(&backup);
    }
    Ok(())
}

/// Copies with `fsync` and a check of the size; time of change and permissions are taken over.
/// Without `overwrite` exclusively (`create_new`), with `overwrite` through a temporary file in the
/// target folder that only replaces the old target after a successful check.
fn copy_verified(source: &Path, dest: &Path, overwrite: bool) -> io::Result<()> {
    if !overwrite {
        return write_copy(source, dest);
    }
    let temp = temp_path_for(dest);
    write_copy(source, &temp)?;
    if let Err(error) = fs::rename(&temp, dest) {
        let _ = fs::remove_file(&temp);
        return Err(error);
    }
    Ok(())
}

fn write_copy(source: &Path, dest: &Path) -> io::Result<()> {
    let meta = fs::metadata(source)?;
    let mut input = File::open(source)?;
    // create_new: atomic, an existing target is never touched (AlreadyExists).
    let mut output = OpenOptions::new().write(true).create_new(true).open(dest)?;
    let result = (|| {
        io::copy(&mut input, &mut output)?;
        let mut times = FileTimes::new();
        if let Ok(modified) = meta.modified() {
            times = times.set_modified(modified);
        }
        if let Ok(accessed) = meta.accessed() {
            times = times.set_accessed(accessed);
        }
        let _ = output.set_times(times);
        output.sync_all()?;
        let written = output.metadata()?.len();
        if written != meta.len() {
            return Err(io::Error::other(format!(
                "Kopie unvollständig ({written} von {} Bytes)",
                meta.len()
            )));
        }
        output.set_permissions(meta.permissions())
    })();
    drop(output);
    if result.is_err() {
        let _ = fs::remove_file(dest);
    }
    result
}

fn temp_path_for(dest: &Path) -> PathBuf {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let name = dest
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    dest.with_file_name(format!(
        ".{name}.mediasorter-{}-{n}.tmp",
        std::process::id()
    ))
}

fn is_cross_device(error: &io::Error) -> bool {
    #[cfg(windows)]
    const CROSS_DEVICE: i32 = 17; // ERROR_NOT_SAME_DEVICE
    #[cfg(not(windows))]
    const CROSS_DEVICE: i32 = 18; // EXDEV
    error.kind() == io::ErrorKind::CrossesDevices || error.raw_os_error() == Some(CROSS_DEVICE)
}

fn path_exists(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok()
}

/// Same file (same canonical path) – also notices paths that only differ in upper and lower
/// case on Windows.
fn same_file(a: &Path, b: &Path) -> bool {
    if a == b {
        // Also without `canonicalize` (fails e.g. on some network/RAM drives on Windows).
        return path_exists(a);
    }
    match (fs::canonicalize(a), fs::canonicalize(b)) {
        (Ok(a), Ok(b)) => a == b,
        _ => false,
    }
}

/// Like [`same_file`], but also notices what the path does not tell: the same folder through two drives (`\\nas` and
/// `\\192.168…`, mounted twice) and different case on memory cards on Linux. Two hard links
/// count as one file too. Size and time count as well, in case a network drive has no real file numbers.
fn one_file(a: &Path, b: &Path) -> bool {
    let facts = |path: &Path| fs::metadata(path).ok().map(|meta| (meta.len(), meta.modified().ok()));
    same_file(a, b) || facts(a).is_some_and(|a| Some(a) == facts(b)) && same_file::is_same_file(a, b).unwrap_or(false)
}

/// May `copy` go because `kept` contains the same picture as its own file? No, if `kept` is missing or both paths lead
/// to the same file: a folder can be in the library twice (link, network drive).
pub fn is_spare_copy(copy: &Path, kept: &Path) -> bool {
    let size = |path: &Path| fs::metadata(path).ok().filter(fs::Metadata::is_file).map(|meta| meta.len());
    size(copy).is_some_and(|bytes| size(kept) == Some(bytes)) && !one_file(copy, kept)
}

fn describe_io(error: &io::Error) -> String {
    match error.kind() {
        io::ErrorKind::NotFound => "Datei nicht gefunden".to_owned(),
        io::ErrorKind::PermissionDenied => format!("Keine Berechtigung ({error})"),
        io::ErrorKind::AlreadyExists => "Ziel existiert bereits".to_owned(),
        io::ErrorKind::StorageFull => "Kein Speicherplatz mehr auf dem Ziellaufwerk".to_owned(),
        io::ErrorKind::ReadOnlyFilesystem => "Das Laufwerk ist schreibgeschützt".to_owned(),
        io::ErrorKind::FileTooLarge => {
            "Datei zu groß für das Ziel-Dateisystem (FAT32: höchstens 4 GB)".to_owned()
        }
        io::ErrorKind::InvalidFilename => {
            "Der Dateiname ist auf dem Ziellaufwerk ungültig oder zu lang".to_owned()
        }
        io::ErrorKind::IsADirectory => "Am Ziel liegt ein Ordner gleichen Namens".to_owned(),
        io::ErrorKind::ResourceBusy | io::ErrorKind::ExecutableFileBusy => {
            "Die Datei wird gerade von einem anderen Programm verwendet".to_owned()
        }
        // ERROR_SHARING_VIOLATION / ERROR_LOCK_VIOLATION: the file is open in another program.
        _ if cfg!(windows) && matches!(error.raw_os_error(), Some(32 | 33)) => {
            "Die Datei wird gerade von einem anderen Programm verwendet".to_owned()
        }
        _ => error.to_string(),
    }
}

// ---------------------------------------------------------------------------------------------
// XMP-Sidecars
// ---------------------------------------------------------------------------------------------

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum SidecarKind {
    /// `IMG.xmp` (Lightroom/digiKam)
    Stem,
    /// `IMG.JPG.xmp` (darktable)
    Full,
}

#[derive(Clone, Debug)]
struct Sidecar {
    path: PathBuf,
    kind: SidecarKind,
}

impl Sidecar {
    /// Sidecar path for the new media file, the spelling of the extension is kept.
    fn dest_for(&self, media_dest: &Path) -> PathBuf {
        let ext = self.path.extension().unwrap_or_default();
        match self.kind {
            SidecarKind::Stem => media_dest.with_extension(ext),
            SidecarKind::Full => {
                let mut name: OsString = media_dest.file_name().unwrap_or_default().to_owned();
                name.push(".");
                name.push(ext);
                media_dest.with_file_name(name)
            }
        }
    }
}

/// Returns the XMP sidecars of `media` that really exist.
fn find_sidecars(media: &Path) -> Vec<Sidecar> {
    if is_xmp(media) || media.file_name().is_none() {
        return Vec::new();
    }
    let mut found: Vec<Sidecar> = Vec::new();
    let mut add = |path: PathBuf, kind| {
        if path.is_file()
            && !found
                .iter()
                .any(|s| s.path == path || one_file(&s.path, &path))
        {
            found.push(Sidecar { path, kind });
        }
    };
    for ext in ["xmp", "XMP"] {
        if media.extension().is_some() {
            add(media.with_extension(ext), SidecarKind::Stem);
        }
        let mut name: OsString = media.file_name().unwrap_or_default().to_owned();
        name.push(".");
        name.push(ext);
        add(media.with_file_name(name), SidecarKind::Full);
    }
    found
}

/// Is there another file next to `media` (which may be gone already) that is not XMP and has
/// the same stem (`IMG.CR2` for `IMG.JPG`)? Then `IMG.xmp` belongs to it too.
fn has_other_stem_sibling(media: &Path) -> bool {
    SiblingIndex::default().has_other(media)
}

/// Cached folder contents (files that are not XMP, with extension, by lower-case
/// stem) for [`has_other_stem_sibling`]. Without a cache every file with an `IMG.xmp` costs a
/// full folder scan – quadratic with 10,000 RAWs with sidecars in one folder.
/// During an operation, files that come and go are entered.
#[derive(Default)]
struct SiblingIndex {
    dirs: HashMap<PathBuf, HashMap<String, Vec<OsString>>>,
}

impl SiblingIndex {
    fn has_other(&mut self, media: &Path) -> bool {
        let (Some(dir), Some(key), Some(name)) =
            (dir_key(media), stem_key(media), media.file_name())
        else {
            return false;
        };
        let entries = self.dirs.entry(dir).or_insert_with_key(|dir| scan_stems(dir));
        entries
            .get(&key)
            .is_some_and(|names| names.iter().any(|n| !same_name(n, name)))
    }

    fn removed(&mut self, path: &Path) {
        let (Some(dir), Some(key), Some(name)) = (dir_key(path), stem_key(path), path.file_name())
        else {
            return;
        };
        if let Some(names) = self.dirs.get_mut(&dir).and_then(|m| m.get_mut(&key)) {
            names.retain(|n| !same_name(n, name));
        }
    }

    fn added(&mut self, path: &Path) {
        if is_xmp(path) || path.extension().is_none() {
            return;
        }
        let (Some(dir), Some(key), Some(name)) = (dir_key(path), stem_key(path), path.file_name())
        else {
            return;
        };
        if let Some(entries) = self.dirs.get_mut(&dir) {
            entries.entry(key).or_default().push(name.to_owned());
        }
    }
}

fn dir_key(path: &Path) -> Option<PathBuf> {
    match path.parent() {
        Some(p) if !p.as_os_str().is_empty() => Some(p.components().collect()),
        Some(_) => Some(PathBuf::from(".")),
        None => None,
    }
}

fn stem_key(path: &Path) -> Option<String> {
    path.file_stem()
        .map(|stem| stem.to_string_lossy().to_lowercase())
}

fn same_name(a: &std::ffi::OsStr, b: &std::ffi::OsStr) -> bool {
    if cfg!(windows) {
        a.to_string_lossy().to_lowercase() == b.to_string_lossy().to_lowercase()
    } else {
        a == b
    }
}

fn scan_stems(dir: &Path) -> HashMap<String, Vec<OsString>> {
    let mut map: HashMap<String, Vec<OsString>> = HashMap::new();
    let Ok(entries) = fs::read_dir(dir) else {
        return map;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let path = Path::new(&name);
        if path.extension().is_none() || is_xmp(path) {
            continue;
        }
        if !entry.file_type().is_ok_and(|t| t.is_file()) {
            continue;
        }
        if let Some(key) = stem_key(path) {
            map.entry(key).or_default().push(name.clone());
        }
    }
    map
}

// ---------------------------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;
    use std::time::{Duration, SystemTime};

    struct TempDir(PathBuf);

    impl TempDir {
        fn new_in(base: &Path) -> Self {
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let n = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = base.join(format!(
                "mediasorter-fileops-test-{}-{n}",
                std::process::id()
            ));
            let _ = fs::remove_dir_all(&path);
            fs::create_dir_all(&path).unwrap();
            Self(path)
        }
        fn new() -> Self {
            Self::new_in(&std::env::temp_dir())
        }
        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn write(path: &Path, content: &str) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, content).unwrap();
    }

    fn read(path: &Path) -> String {
        fs::read_to_string(path).unwrap()
    }

    fn no_progress() -> impl FnMut(usize, usize) {
        |_, _| {}
    }

    fn dt(y: i32, m: u32, d: u32) -> Option<NaiveDateTime> {
        NaiveDate::from_ymd_opt(y, m, d).and_then(|d| d.and_hms_opt(12, 0, 0))
    }

    #[test]
    fn move_carries_both_sidecar_kinds_and_creates_target() {
        let tmp = TempDir::new();
        let src = tmp.path().join("src");
        let dst = tmp.path().join("ziel/tief/drin");
        write(&src.join("IMG.JPG"), "bild");
        write(&src.join("IMG.xmp"), "stem");
        write(&src.join("IMG.JPG.xmp"), "full");
        let report = move_files(
            &[src.join("IMG.JPG")],
            &dst,
            Conflict::Skip,
            &mut no_progress(),
        )
        .unwrap();
        assert!(report.is_complete(), "{report:?}");
        assert_eq!(
            report.done,
            vec![(src.join("IMG.JPG"), dst.join("IMG.JPG"))]
        );
        assert_eq!(report.sidecars.len(), 2);
        assert_eq!(read(&dst.join("IMG.JPG")), "bild");
        assert_eq!(read(&dst.join("IMG.xmp")), "stem");
        assert_eq!(read(&dst.join("IMG.JPG.xmp")), "full");
        assert!(
            fs::read_dir(&src).unwrap().next().is_none(),
            "Quelle sollte leer sein"
        );
    }

    #[test]
    fn conflict_skip_keeps_both_files_untouched() {
        let tmp = TempDir::new();
        let (src, dst) = (tmp.path().join("a"), tmp.path().join("b"));
        write(&src.join("x.jpg"), "neu");
        write(&dst.join("x.jpg"), "alt");
        let report = move_files(
            &[src.join("x.jpg")],
            &dst,
            Conflict::Skip,
            &mut no_progress(),
        )
        .unwrap();
        assert!(report.done.is_empty());
        assert_eq!(report.skipped.len(), 1);
        assert_eq!(read(&src.join("x.jpg")), "neu");
        assert_eq!(read(&dst.join("x.jpg")), "alt");
    }

    #[test]
    fn conflict_rename_numbers_and_carries_sidecar_with_new_name() {
        let tmp = TempDir::new();
        let (src, dst) = (tmp.path().join("a"), tmp.path().join("b"));
        write(&src.join("x.jpg"), "neu");
        write(&src.join("x.xmp"), "meta");
        write(&dst.join("x.jpg"), "alt");
        write(&dst.join("x (2).jpg"), "alt2");
        let report = move_files(
            &[src.join("x.jpg")],
            &dst,
            Conflict::Rename,
            &mut no_progress(),
        )
        .unwrap();
        assert_eq!(
            report.done,
            vec![(src.join("x.jpg"), dst.join("x (3).jpg"))]
        );
        assert_eq!(read(&dst.join("x (3).jpg")), "neu");
        assert_eq!(read(&dst.join("x (3).xmp")), "meta");
        assert_eq!(read(&dst.join("x.jpg")), "alt");
        assert_eq!(read(&dst.join("x (2).jpg")), "alt2");
    }

    #[test]
    fn rename_avoids_sidecar_collisions_too() {
        let tmp = TempDir::new();
        let (src, dst) = (tmp.path().join("a"), tmp.path().join("b"));
        write(&src.join("x.jpg"), "neu");
        write(&src.join("x.jpg.xmp"), "meta");
        // Main file free, but an orphaned sidecar at the target → do not overwrite.
        write(&dst.join("x.jpg.xmp"), "fremd");
        let report = move_files(
            &[src.join("x.jpg")],
            &dst,
            Conflict::Rename,
            &mut no_progress(),
        )
        .unwrap();
        assert_eq!(report.done[0].1, dst.join("x (2).jpg"));
        assert_eq!(read(&dst.join("x.jpg.xmp")), "fremd");
        assert_eq!(read(&dst.join("x (2).jpg.xmp")), "meta");
    }

    #[test]
    fn conflict_overwrite_replaces_but_not_within_same_batch() {
        let tmp = TempDir::new();
        let dst = tmp.path().join("ziel");
        write(&tmp.path().join("a/IMG.jpg"), "a");
        write(&tmp.path().join("b/IMG.jpg"), "b");
        write(&dst.join("IMG.jpg"), "alt");
        let files = [tmp.path().join("a/IMG.jpg"), tmp.path().join("b/IMG.jpg")];
        let report = move_files(&files, &dst, Conflict::Overwrite, &mut no_progress()).unwrap();
        assert!(report.is_complete(), "{report:?}");
        assert_eq!(read(&dst.join("IMG.jpg")), "a");
        assert_eq!(read(&dst.join("IMG (2).jpg")), "b");
    }

    #[test]
    fn copy_overwrite_uses_temp_and_preserves_mtime() {
        let tmp = TempDir::new();
        let src = tmp.path().join("a/f.jpg");
        let dst = tmp.path().join("b");
        write(&src, "inhalt");
        let old = SystemTime::UNIX_EPOCH + Duration::from_secs(1_500_000_000);
        File::options()
            .write(true)
            .open(&src)
            .unwrap()
            .set_modified(old)
            .unwrap();
        write(&dst.join("f.jpg"), "alt-und-länger");
        let report = copy_files(
            std::slice::from_ref(&src),
            &dst,
            Conflict::Overwrite,
            &mut no_progress(),
        )
        .unwrap();
        assert!(report.is_complete(), "{report:?}");
        assert_eq!(read(&src), "inhalt");
        assert_eq!(read(&dst.join("f.jpg")), "inhalt");
        assert_eq!(
            fs::metadata(dst.join("f.jpg")).unwrap().modified().unwrap(),
            old
        );
        let leftovers: Vec<_> = fs::read_dir(&dst)
            .unwrap()
            .flatten()
            .map(|e| e.file_name())
            .collect();
        assert_eq!(leftovers.len(), 1, "no temp files: {leftovers:?}");
    }

    #[test]
    fn copy_keeps_sources_and_copies_sidecars() {
        let tmp = TempDir::new();
        let src = tmp.path().join("a");
        write(&src.join("v.mp4"), "video");
        write(&src.join("v.mp4.XMP"), "meta");
        let r = copy_files(
            &[src.join("v.mp4")],
            &tmp.path().join("b"),
            Conflict::Skip,
            &mut no_progress(),
        )
        .unwrap();
        assert!(r.is_complete(), "{r:?}");
        assert_eq!(read(&tmp.path().join("b/v.mp4.XMP")), "meta");
        assert!(src.join("v.mp4").exists() && src.join("v.mp4.XMP").exists());
    }

    #[test]
    fn copy_into_same_dir_renames_or_skips() {
        let tmp = TempDir::new();
        let f = tmp.path().join("bild.png");
        write(&f, "x");
        let r = copy_files(
            std::slice::from_ref(&f),
            tmp.path(),
            Conflict::Rename,
            &mut no_progress(),
        )
        .unwrap();
        assert_eq!(r.done[0].1, tmp.path().join("bild (2).png"));
        let r = copy_files(
            std::slice::from_ref(&f),
            tmp.path(),
            Conflict::Overwrite,
            &mut no_progress(),
        )
        .unwrap();
        assert!(r.done.is_empty() && r.skipped.len() == 1);
        assert_eq!(read(&f), "x");
    }

    #[test]
    fn move_into_own_folder_is_skipped() {
        let tmp = TempDir::new();
        let f = tmp.path().join("bild.png");
        write(&f, "x");
        for conflict in [Conflict::Overwrite, Conflict::Rename, Conflict::Skip] {
            let r = move_files(
                std::slice::from_ref(&f),
                tmp.path(),
                conflict,
                &mut no_progress(),
            )
            .unwrap();
            assert!(r.done.is_empty());
            assert_eq!(r.skipped[0].1, "Liegt bereits am Ziel");
            assert_eq!(read(&f), "x");
        }
    }

    #[test]
    fn missing_files_are_reported_and_others_continue() {
        let tmp = TempDir::new();
        let ok = tmp.path().join("ok.jpg");
        write(&ok, "x");
        let files = [tmp.path().join("fehlt.jpg"), ok.clone(), PathBuf::from("/")];
        let mut calls = Vec::new();
        let report = move_files(
            &files,
            &tmp.path().join("z"),
            Conflict::Skip,
            &mut |d, t| calls.push((d, t)),
        )
        .unwrap();
        assert_eq!(report.done.len(), 1);
        assert_eq!(report.failed.len(), 2);
        assert!(report
            .failed
            .iter()
            .any(|(_, m)| m == "Datei nicht gefunden"));
        assert_eq!(calls.first(), Some(&(1, 3)));
        assert_eq!(calls.last(), Some(&(3, 3)));
    }

    #[test]
    fn target_is_a_file_is_an_error() {
        let tmp = TempDir::new();
        let f = tmp.path().join("f.jpg");
        write(&f, "x");
        assert!(move_files(
            std::slice::from_ref(&f),
            &f,
            Conflict::Skip,
            &mut no_progress()
        )
        .is_err());
    }

    #[test]
    fn shared_stem_sidecar_is_copied_until_last_sibling_moves() {
        let tmp = TempDir::new();
        let (src, dst) = (tmp.path().join("a"), tmp.path().join("b"));
        write(&src.join("IMG.JPG"), "jpg");
        write(&src.join("IMG.CR2"), "raw");
        write(&src.join("IMG.xmp"), "meta");
        // Only the JPEG: the sidecar is copied, the original stays with the RAW.
        let r = move_files(
            &[src.join("IMG.JPG")],
            &dst,
            Conflict::Skip,
            &mut no_progress(),
        )
        .unwrap();
        assert!(r.is_complete(), "{r:?}");
        assert!(src.join("IMG.xmp").exists() && dst.join("IMG.xmp").exists());

        // Both in one go: exactly one sidecar at the target, the source is empty.
        let dst2 = tmp.path().join("c");
        write(&src.join("IMG.JPG"), "jpg");
        let files = [src.join("IMG.JPG"), src.join("IMG.CR2")];
        let r = move_files(&files, &dst2, Conflict::Skip, &mut no_progress()).unwrap();
        assert!(r.is_complete(), "{r:?}");
        assert_eq!(read(&dst2.join("IMG.xmp")), "meta");
        assert!(fs::read_dir(&src).unwrap().next().is_none());
    }

    #[test]
    fn move_by_copy_moves_and_verifies() {
        let tmp = TempDir::new();
        let (src, dst) = (tmp.path().join("a.bin"), tmp.path().join("b.bin"));
        let data = vec![7u8; 300_000];
        fs::write(&src, &data).unwrap();
        move_by_copy(&src, &dst, false).unwrap();
        assert!(!src.exists());
        assert_eq!(fs::read(&dst).unwrap(), data);
        // No replacing without overwrite.
        fs::write(&src, b"x").unwrap();
        let err = move_by_copy(&src, &dst, false).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::AlreadyExists);
        assert_eq!(fs::read(&dst).unwrap(), data);
        assert!(src.exists());
        // Replace with overwrite.
        move_by_copy(&src, &dst, true).unwrap();
        assert_eq!(fs::read(&dst).unwrap(), b"x");
        assert!(!src.exists());
    }

    #[test]
    fn move_no_clobber_refuses_existing_target() {
        let tmp = TempDir::new();
        let (a, b) = (tmp.path().join("a"), tmp.path().join("b"));
        write(&a, "a");
        write(&b, "b");
        assert_eq!(
            move_no_clobber(&a, &b).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
        assert_eq!((read(&a), read(&b)), ("a".to_owned(), "b".to_owned()));
    }

    #[test]
    fn cancel_flag_stops_and_reports_rest() {
        let tmp = TempDir::new();
        let jobs: Vec<_> = (0..3)
            .map(|i| {
                let s = tmp.path().join(format!("{i}.jpg"));
                write(&s, "x");
                (s, tmp.path().join(format!("z/{i}.jpg")))
            })
            .collect();
        let cancel = AtomicBool::new(false);
        let report = transfer(
            &jobs,
            TransferMode::Move,
            Conflict::Skip,
            &cancel,
            &mut |done, _| {
                if done == 1 {
                    cancel.store(true, Ordering::Relaxed);
                }
            },
        );
        assert!(report.cancelled);
        assert_eq!(report.done.len(), 1);
        assert_eq!(report.skipped.len(), 2);
        assert!(jobs[1].0.exists() && jobs[2].0.exists());
    }

    #[test]
    fn next_name_counts_up() {
        assert_eq!(
            next_free_name(Path::new("/d/a.jpg"), 1),
            Path::new("/d/a (2).jpg")
        );
        assert_eq!(
            next_free_name(Path::new("/d/a (2).jpg"), 1),
            Path::new("/d/a (3).jpg")
        );
        assert_eq!(
            next_free_name(Path::new("/d/noext"), 2),
            Path::new("/d/noext (3)")
        );
        assert_eq!(
            next_free_name(Path::new("/d/x (0).jpg"), 1),
            Path::new("/d/x (0) (2).jpg")
        );
    }

    #[test]
    fn file_name_validation() {
        for bad in [
            "",
            "  ",
            ".",
            "..",
            "a/b",
            "a\\b",
            "a:b",
            "x?",
            "a*",
            "a<b>",
            "q\"",
            "p|",
            "name.",
            "name ",
            "CON",
            "con.jpg",
            "Lpt1",
            "COM¹.png",
            "NUL .txt",
            "tab\tx",
        ] {
            assert!(
                validate_file_name(bad).is_err(),
                "{bad:?} should be invalid"
            );
        }
        for good in [
            "Urlaub 2023.jpg",
            "Äpfel & Birnen",
            ".hidden",
            "CONSOLE.jpg",
            "COM10",
            "a (2).jpg",
        ] {
            assert!(
                validate_file_name(good).is_ok(),
                "{good:?} should be valid"
            );
        }
        assert!(validate_file_name(&"a".repeat(256)).is_err());
    }

    #[test]
    fn sanitize_examples() {
        assert_eq!(sanitize_component("Frankfurt/Oder"), "Frankfurt-Oder");
        assert_eq!(sanitize_component("  a:b*c?  "), "a-b_c_");
        assert_eq!(sanitize_component("Ende..."), "Ende");
        assert_eq!(sanitize_component("Ende . . "), "Ende");
        assert_eq!(sanitize_component("CON"), "CON_");
        assert_eq!(sanitize_component("aux.txt"), "aux_.txt");
        assert_eq!(sanitize_component("com3"), "com3_");
        assert_eq!(sanitize_component(".."), "");
        assert_eq!(sanitize_component("a\u{0007}b\nc"), "ab c");
        assert_eq!(sanitize_component("ä".repeat(200).as_str()).len(), 254);
        for s in ["x:y", "CON", "a. ", "\"q\"", "LPT9.x", "  .  x\t"] {
            let clean = sanitize_component(s);
            assert!(validate_file_name(&clean).is_ok(), "{s:?} → {clean:?}");
        }
    }

    #[test]
    fn camera_label_merges() {
        assert_eq!(
            camera_label(Some("Canon"), Some("Canon EOS 5D")).as_deref(),
            Some("Canon EOS 5D")
        );
        assert_eq!(
            camera_label(Some("NIKON CORPORATION"), Some("NIKON D750")).as_deref(),
            Some("NIKON D750")
        );
        assert_eq!(
            camera_label(Some("Apple"), Some("iPhone 12")).as_deref(),
            Some("Apple iPhone 12")
        );
        assert_eq!(camera_label(None, Some(" X100 ")).as_deref(), Some("X100"));
        assert_eq!(camera_label(Some(""), None), None);
    }

    #[test]
    fn template_rendering() {
        let t = dt(2023, 3, 7);
        assert_eq!(
            render_template(DEFAULT_TEMPLATE, t, None, None),
            Path::new("2023/2023-03 März")
        );
        assert_eq!(
            render_template("{jahr}/{monat}/{tag}", t, None, None),
            Path::new("2023/03/07")
        );
        assert_eq!(
            render_template("{Year}\\{monthname}", dt(1999, 12, 31), None, None),
            Path::new("1999/Dezember")
        );
        assert_eq!(
            render_template(DEFAULT_TEMPLATE, None, None, None),
            Path::new(NO_DATE_FOLDER)
        );
        assert_eq!(
            render_template("{ort}/{jahr}", None, Some("Berlin"), None),
            Path::new("Berlin/Ohne Datum")
        );
        assert_eq!(
            render_template("{jahr} - {ort}", t, None, None),
            Path::new("2023")
        );
        assert_eq!(
            render_template("{jahr} - {ort}", t, Some("Köln"), None),
            Path::new("2023 - Köln")
        );
        assert_eq!(
            render_template("{ort}/{kamera}", t, Some("  "), None),
            Path::new("Ohne Ort/Unbekannte Kamera")
        );
        assert_eq!(
            render_template("{kamera}", t, None, Some("Canon EOS R5")),
            Path::new("Canon EOS R5")
        );
        assert_eq!(
            render_template("{ort}", t, Some("Frankfurt/Oder"), None),
            Path::new("Frankfurt-Oder")
        );
        assert_eq!(
            render_template("/../{jahr}/./x:y/{unbekannt}", t, None, None),
            Path::new("2023/x-y/{unbekannt}")
        );
        assert_eq!(render_template("{jahr", t, None, None), Path::new("{jahr"));
        assert_eq!(render_template("", t, None, None), PathBuf::new());
        for month in 1..=12 {
            let p = render_template("{monat} {monatsname}", dt(2020, month, 1), None, None);
            assert_eq!(
                p,
                PathBuf::from(format!("{month:02} {}", MONTH_NAMES[month as usize - 1]))
            );
        }
    }

    #[test]
    fn plan_skips_in_place_and_deduplicates() {
        let root = Path::new("/fotos");
        let items = vec![
            (
                PathBuf::from("/fotos/2023/2023-07 Juli/IMG_1.JPG"),
                dt(2023, 7, 1),
                None,
            ),
            (PathBuf::from("/import/IMG_1.jpg"), dt(2023, 7, 2), None),
            (PathBuf::from("/import/b/IMG_2.JPG"), dt(2023, 7, 3), None),
            (PathBuf::from("/import/c/IMG_2.JPG"), dt(2023, 7, 4), None),
            (
                PathBuf::from("/import/scan.png"),
                None,
                Some("Rom".to_owned()),
            ),
        ];
        let plan = plan_auto_sort(&items, root, DEFAULT_TEMPLATE);
        assert_eq!(
            plan.skipped,
            vec![(items[0].0.clone(), "Liegt bereits am Ziel".to_owned())]
        );
        let d = Path::new("/fotos/2023/2023-07 Juli");
        assert_eq!(
            plan.moves,
            vec![
                (items[1].0.clone(), d.join("IMG_1 (2).jpg")),
                (items[2].0.clone(), d.join("IMG_2.JPG")),
                (items[3].0.clone(), d.join("IMG_2 (2).JPG")),
                (items[4].0.clone(), root.join("Ohne Datum/scan.png")),
            ]
        );
        let with_camera = plan_auto_sort_items(
            &[SortItem {
                path: "/x/a.jpg".into(),
                taken: dt(2021, 1, 2),
                place: None,
                camera: Some("Pixel 7".into()),
            }],
            root,
            "{kamera}/{jahr}",
        );
        assert_eq!(
            with_camera.moves[0].1,
            Path::new("/fotos/Pixel 7/2021/a.jpg")
        );
    }

    #[test]
    fn execute_plan_end_to_end() {
        let tmp = TempDir::new();
        let inbox = tmp.path().join("eingang");
        let root = tmp.path().join("sortiert");
        write(&inbox.join("a.jpg"), "a");
        write(&inbox.join("a.xmp"), "ax");
        write(&inbox.join("b.jpg"), "b");
        write(&root.join("2022/2022-05 Mai/c.jpg"), "c");
        let items = vec![
            (inbox.join("a.jpg"), dt(2022, 5, 14), None),
            (inbox.join("b.jpg"), None, None),
            (root.join("2022/2022-05 Mai/c.jpg"), dt(2022, 5, 1), None),
        ];
        let plan = plan_auto_sort(&items, &root, DEFAULT_TEMPLATE);
        assert_eq!(plan.moves.len(), 2);
        let report = execute_plan(&plan, Conflict::Rename, &mut no_progress()).unwrap();
        assert!(report.is_complete(), "{report:?}");
        assert_eq!(read(&root.join("2022/2022-05 Mai/a.jpg")), "a");
        assert_eq!(read(&root.join("2022/2022-05 Mai/a.xmp")), "ax");
        assert_eq!(read(&root.join("Ohne Datum/b.jpg")), "b");
        assert_eq!(read(&root.join("2022/2022-05 Mai/c.jpg")), "c");
    }

    #[test]
    fn rename_file_behaviour() {
        let tmp = TempDir::new();
        let f = tmp.path().join("IMG_1.JPG");
        write(&f, "x");
        write(&tmp.path().join("IMG_1.xmp"), "s");
        write(&tmp.path().join("IMG_1.JPG.xmp"), "f");
        write(&tmp.path().join("belegt.JPG"), "y");

        assert!(rename_file(&f, "a/b").is_err());
        assert!(rename_file(&f, "CON").is_err());
        assert!(rename_file(&f, "belegt").is_err());
        assert!(rename_file(&tmp.path().join("fehlt.jpg"), "neu").is_err());
        assert_eq!(read(&f), "x");
        assert_eq!(read(&tmp.path().join("belegt.JPG")), "y");

        let new = rename_file(&f, "  Urlaub  ").unwrap();
        assert_eq!(new, tmp.path().join("Urlaub.JPG"));
        assert_eq!(read(&new), "x");
        assert_eq!(read(&tmp.path().join("Urlaub.xmp")), "s");
        assert_eq!(read(&tmp.path().join("Urlaub.JPG.xmp")), "f");
        assert!(!f.exists());

        let lower = rename_file(&new, "urlaub.jpg").unwrap();
        assert_eq!(lower, tmp.path().join("urlaub.jpg"));
        assert_eq!(read(&lower), "x");
        assert_eq!(rename_file(&lower, "urlaub.jpg").unwrap(), lower);
    }

    #[test]
    fn rename_file_rejects_sidecar_collision() {
        let tmp = TempDir::new();
        let f = tmp.path().join("a.jpg");
        write(&f, "x");
        write(&tmp.path().join("a.xmp"), "s");
        write(&tmp.path().join("b.xmp"), "fremd");
        assert!(rename_file(&f, "b").is_err());
        assert!(f.exists());
        assert_eq!(read(&tmp.path().join("b.xmp")), "fremd");
    }

    // ---- Review-Tests -------------------------------------------------------------------------

    #[test]
    fn overwrite_never_clobbers_sidecar_created_in_same_batch() {
        // a/x.jpg + a/x.xmp and b/x.png + b/x.xmp → both want ziel/x.xmp.
        let tmp = TempDir::new();
        let dst = tmp.path().join("ziel");
        write(&tmp.path().join("a/x.jpg"), "jpg");
        write(&tmp.path().join("a/x.xmp"), "meta-jpg");
        write(&tmp.path().join("b/x.png"), "png");
        write(&tmp.path().join("b/x.xmp"), "meta-png");
        let files = [tmp.path().join("a/x.jpg"), tmp.path().join("b/x.png")];
        let report = move_files(&files, &dst, Conflict::Overwrite, &mut no_progress()).unwrap();
        assert!(report.failed.is_empty(), "{report:?}");
        assert_eq!(read(&dst.join("x.jpg")), "jpg");
        assert_eq!(read(&dst.join("x.xmp")), "meta-jpg", "sidecar of x.jpg destroyed");
        let png = &report.done[1].1;
        assert_eq!(read(png), "png");
        assert_eq!(read(&png.with_extension("xmp")), "meta-png");
    }

    #[cfg(unix)]
    #[test]
    fn cross_device_overwrite_keeps_old_target_if_source_cannot_be_deleted() {
        use std::os::unix::fs::PermissionsExt;
        let tmp = TempDir::new();
        let src_dir = tmp.path().join("ro");
        let src = src_dir.join("f.jpg");
        let dst = tmp.path().join("f.jpg");
        write(&src, "neu");
        write(&dst, "alt");
        fs::set_permissions(&src_dir, fs::Permissions::from_mode(0o555)).unwrap();
        let probe = fs::remove_file(&src);
        let result = move_by_copy(&src, &dst, true);
        fs::set_permissions(&src_dir, fs::Permissions::from_mode(0o755)).unwrap();
        if probe.is_ok() {
            return; // cannot be recreated as root
        }
        assert!(result.is_err());
        assert_eq!(read(&src), "neu");
        assert_eq!(read(&dst), "alt", "the old target must not get lost on a failure");
        assert_eq!(fs::read_dir(tmp.path()).unwrap().count(), 2, "no temp leftovers");
    }

    #[test]
    fn overwrite_does_not_touch_directory_with_same_name() {
        let tmp = TempDir::new();
        let dst = tmp.path().join("ziel");
        write(&tmp.path().join("a/x.jpg"), "jpg");
        write(&dst.join("x.jpg/inhalt.txt"), "wichtig");
        for mode in [TransferMode::Move, TransferMode::Copy] {
            let src = tmp.path().join("a/x.jpg");
            write(&src, "jpg");
            let jobs = [(src.clone(), dst.join("x.jpg"))];
            let never = AtomicBool::new(false);
            let r = transfer(&jobs, mode, Conflict::Overwrite, &never, &mut no_progress());
            assert!(r.failed.is_empty(), "{r:?}");
            assert_eq!(read(&dst.join("x.jpg/inhalt.txt")), "wichtig");
            assert_eq!(read(&r.done[0].1), "jpg");
            let _ = fs::remove_file(&r.done[0].1);
        }
    }

    #[test]
    fn explicitly_listed_sidecar_is_not_reported_as_failure() {
        let tmp = TempDir::new();
        let src = tmp.path().join("a");
        write(&src.join("x.jpg"), "jpg");
        write(&src.join("x.xmp"), "meta");
        let dst = tmp.path().join("b");
        let files = [src.join("x.jpg"), src.join("x.xmp")];
        let r = move_files(&files, &dst, Conflict::Rename, &mut no_progress()).unwrap();
        assert!(r.failed.is_empty(), "{r:?}");
        assert_eq!(read(&dst.join("x.xmp")), "meta");
        assert!(!dst.join("x (2).xmp").exists());
        let files = [dst.join("x.jpg"), dst.join("x.xmp")];
        let r = copy_files(&files, &tmp.path().join("c"), Conflict::Rename, &mut no_progress())
            .unwrap();
        assert!(r.failed.is_empty(), "{r:?}");
        assert!(!tmp.path().join("c/x (2).xmp").exists(), "Sidecar doppelt kopiert");
    }

    #[cfg(unix)]
    #[test]
    fn conflict_rename_keeps_non_utf8_name_bytes() {
        use std::os::unix::ffi::OsStrExt;
        let tmp = TempDir::new();
        let name = std::ffi::OsStr::from_bytes(b"Bild\xe4.jpg");
        let src = tmp.path().join("a").join(name);
        let dst = tmp.path().join("b");
        fs::create_dir_all(src.parent().unwrap()).unwrap();
        fs::write(&src, "neu").unwrap();
        fs::create_dir_all(&dst).unwrap();
        fs::write(dst.join(name), "alt").unwrap();
        let r = move_files(&[src], &dst, Conflict::Rename, &mut no_progress()).unwrap();
        assert_eq!(
            r.done[0].1.file_name().unwrap().as_bytes(),
            b"Bild\xe4 (2).jpg"
        );
    }

    #[test]
    fn umlauts_and_spaces_in_paths() {
        let tmp = TempDir::new();
        let src = tmp.path().join("Ordner mit Ümläuten/Straße 1.JPG");
        write(&src, "x");
        write(&src.with_extension("xmp"), "m");
        let dst = tmp.path().join("Ziel – Größe (neu)");
        let r = move_files(std::slice::from_ref(&src), &dst, Conflict::Rename, &mut no_progress())
            .unwrap();
        assert!(r.is_complete(), "{r:?}");
        assert_eq!(read(&dst.join("Straße 1.JPG")), "x");
        assert_eq!(read(&dst.join("Straße 1.xmp")), "m");
        let renamed = rename_file(&dst.join("Straße 1.JPG"), "Grüße aus Köln").unwrap();
        assert_eq!(renamed, dst.join("Grüße aus Köln.JPG"));
        assert_eq!(read(&dst.join("Grüße aus Köln.xmp")), "m");
    }

    #[test]
    fn empty_input_is_fine() {
        let tmp = TempDir::new();
        let mut calls = Vec::new();
        let r = move_files(&[], &tmp.path().join("z"), Conflict::Skip, &mut |d, t| {
            calls.push((d, t))
        })
        .unwrap();
        assert!(r.is_complete() && r.done.is_empty());
        assert_eq!(calls, vec![(0, 0)]);
        let plan = plan_auto_sort(&[], tmp.path(), DEFAULT_TEMPLATE);
        assert!(plan.moves.is_empty() && plan.skipped.is_empty());
        assert!(trash_files(&[], false).unwrap().trashed.is_empty());
    }

    #[test]
    fn overwrite_reports_replaced_targets() {
        let tmp = TempDir::new();
        let dst = tmp.path().join("b");
        write(&tmp.path().join("a/x.jpg"), "neu");
        write(&dst.join("x.jpg"), "alt");
        let r = move_files(
            &[tmp.path().join("a/x.jpg")],
            &dst,
            Conflict::Overwrite,
            &mut no_progress(),
        )
        .unwrap();
        assert_eq!(r.overwritten, vec![dst.join("x.jpg")]);
        assert_eq!(read(&dst.join("x.jpg")), "neu");
    }

    /// Leistung: `cargo test --release --lib fileops::tests::perf -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn perf_move_many_files_with_sidecars_in_one_folder() {
        let n = 10_000;
        let tmp = TempDir::new();
        let src = tmp.path().join("raw");
        fs::create_dir_all(&src).unwrap();
        let mut files = Vec::with_capacity(n);
        for i in 0..n {
            let f = src.join(format!("IMG_{i:05}.CR2"));
            fs::write(&f, b"r").unwrap();
            fs::write(f.with_extension("xmp"), b"m").unwrap();
            files.push(f);
        }
        let start = std::time::Instant::now();
        let r = move_files(&files, &tmp.path().join("ziel"), Conflict::Rename, &mut no_progress())
            .unwrap();
        let elapsed = start.elapsed();
        assert!(r.is_complete());
        assert_eq!(r.sidecars.len(), n);
        assert_eq!(fs::read_dir(&src).unwrap().count(), 0);
        println!("move {n} Dateien + {n} Sidecars: {elapsed:?}");
        assert!(elapsed < Duration::from_secs(5), "{elapsed:?}");

        let items: Vec<SortItem> = (0..50_000)
            .map(|i| SortItem {
                path: PathBuf::from(format!("/import/{}/IMG_{:04}.JPG", i % 50, i % 1000)),
                taken: dt(2000 + (i % 20), 1 + (i % 12) as u32, 1),
                place: Some("Köln".into()),
                camera: Some("Canon EOS 5D".into()),
            })
            .collect();
        let start = std::time::Instant::now();
        let plan = plan_auto_sort_items(&items, Path::new("/fotos"), "{jahr}/{monatsname}");
        let elapsed = start.elapsed();
        println!("plan 50k (viele gleiche Namen): {elapsed:?}");
        assert_eq!(plan.moves.len(), 50_000);
        let unique: HashSet<_> = plan.moves.iter().map(|(_, t)| target_key(t)).collect();
        assert_eq!(unique.len(), 50_000);
        assert!(elapsed < Duration::from_secs(1), "{elapsed:?}");
    }

    fn home_temp() -> TempDir {
        let home = std::env::var_os("HOME")
            .or_else(|| std::env::var_os("USERPROFILE"))
            .expect("HOME");
        TempDir::new_in(&PathBuf::from(home))
    }

    #[test]
    fn spare_copies_are_separate_files_with_the_same_size() {
        let tmp = TempDir::new();
        let path = |name: &str| tmp.path().join(name);
        fs::create_dir(path("fotos")).unwrap();
        write(&path("fotos/a.jpg"), "bild");
        write(&path("fotos/a (1).jpg"), "bild");
        write(&path("fotos/b.jpg"), "anderes Bild");
        assert!(is_spare_copy(&path("fotos/a (1).jpg"), &path("fotos/a.jpg")));
        assert!(!is_spare_copy(&path("fotos/a.jpg"), &path("fotos/a.jpg")));
        assert!(!is_spare_copy(&path("fotos/a.jpg"), &path("fotos/b.jpg")));
        assert!(!is_spare_copy(&path("fotos/a.jpg"), &path("fotos/fehlt.jpg")));
        // The same folder under a second name
        #[cfg(unix)]
        {
            std::os::unix::fs::symlink(path("fotos"), path("nochmal")).unwrap();
            assert!(!is_spare_copy(&path("nochmal/a.jpg"), &path("fotos/a.jpg")));
            assert!(is_spare_copy(&path("nochmal/a (1).jpg"), &path("fotos/a.jpg")));
        }
    }

    /// Network drive or memory card: after asking, it is deleted for good, shared sidecars stay here too.
    #[test]
    fn files_on_drives_without_trash_are_removed() {
        let tmp = TempDir::new();
        let path = |name: &str| tmp.path().join(name);
        for name in ["a.jpg", "a.cr2", "a.xmp", "a.jpg.xmp", "b.jpg"] {
            write(&path(name), name);
        }
        let report = remove_files(&[path("a.jpg"), path("fehlt.jpg")], |_| true).unwrap();
        assert_eq!((report.trashed, report.forever), (vec![path("a.jpg")], 1));
        assert_eq!(report.sidecars, vec![path("a.jpg.xmp")]);
        assert_eq!(report.failed.len(), 1);
        let mut left: Vec<_> = fs::read_dir(tmp.path()).unwrap().map(|entry| entry.unwrap().file_name()).collect();
        left.sort();
        assert_eq!(left, ["a.cr2", "a.xmp", "b.jpg"]);
    }

    #[test]
    fn only_some_drives_have_no_trash() {
        assert!(!without_trash(&std::env::temp_dir().join("a.jpg")));
        #[cfg(windows)]
        for path in [r"\\nas\Fotos\a.jpg", r"\\?\UNC\nas\Fotos\a.jpg"] {
            assert!(without_trash(Path::new(path)), "{path}");
        }
    }

    /// Touches the real trash. By hand: `cargo test --lib fileops -- --ignored`.
    #[test]
    #[ignore]
    fn trash_moves_file_and_sidecars_to_system_trash() {
        let tmp = home_temp();
        let f = tmp.path().join("mediasorter-trash-test.jpg");
        let raw = tmp.path().join("mediasorter-trash-test.cr2");
        write(&f, "x");
        write(&raw, "r");
        write(&tmp.path().join("mediasorter-trash-test.xmp"), "s");
        write(&tmp.path().join("mediasorter-trash-test.jpg.xmp"), "f");
        let report = trash_files(&[f.clone(), tmp.path().join("fehlt.jpg")], true).unwrap();
        assert_eq!(report.forever, 0, "hier gibt es einen Papierkorb");
        assert_eq!(report.trashed, vec![f.clone()]);
        assert_eq!(
            report.sidecars,
            vec![tmp.path().join("mediasorter-trash-test.jpg.xmp")]
        );
        assert_eq!(report.failed.len(), 1);
        assert!(!f.exists());
        assert!(
            tmp.path().join("mediasorter-trash-test.xmp").exists(),
            "a shared sidecar stays"
        );
        let report = trash_files(std::slice::from_ref(&raw), false).unwrap();
        assert_eq!(
            report.sidecars,
            vec![tmp.path().join("mediasorter-trash-test.xmp")]
        );
        assert!(fs::read_dir(tmp.path()).unwrap().next().is_none());

        // Clean up: remove our entries from the trash for good.
        #[cfg(any(target_os = "linux", windows))]
        {
            let ours: Vec<_> = trash::os_limited::list()
                .unwrap()
                .into_iter()
                .filter(|item| item.original_parent == tmp.path())
                .collect();
            assert_eq!(ours.len(), 4, "{ours:?}");
            trash::os_limited::purge_all(ours).unwrap();
        }
    }

    /// Real change of device (Linux: /tmp is tmpfs, $HOME is not). Run by hand.
    #[test]
    #[ignore]
    fn move_across_file_systems() {
        let from = TempDir::new();
        let to = home_temp();
        let src = from.path().join("quer.jpg");
        write(&src, "across devices");
        write(&from.path().join("quer.xmp"), "meta");
        write(&to.path().join("quer.jpg"), "alt");
        let err = fs::hard_link(&src, to.path().join("probe")).unwrap_err();
        assert!(is_cross_device(&err), "no change of device? {err:?}");

        let report = move_files(
            std::slice::from_ref(&src),
            to.path(),
            Conflict::Rename,
            &mut no_progress(),
        )
        .unwrap();
        assert!(report.is_complete(), "{report:?}");
        assert_eq!(read(&to.path().join("quer (2).jpg")), "across devices");
        assert_eq!(read(&to.path().join("quer (2).xmp")), "meta");
        assert_eq!(read(&to.path().join("quer.jpg")), "alt");
        assert!(!src.exists());

        write(&src, "neu");
        let report = move_files(
            std::slice::from_ref(&src),
            to.path(),
            Conflict::Overwrite,
            &mut no_progress(),
        )
        .unwrap();
        assert!(report.is_complete(), "{report:?}");
        assert_eq!(read(&to.path().join("quer.jpg")), "neu");
        assert!(!src.exists());
    }

    /// Memory card, USB stick (FAT/exFAT): `a.jpg` and `A.JPG` are the same file. By hand, with such a folder:
    /// `unshare -Urm sh -c 'mount -t tmpfs -o casefold tmpfs X; mkdir X/d; chattr +F X/d; MS_TEST_CASEFOLD=X/d …'`
    #[test]
    #[ignore]
    fn drive_that_ignores_case() {
        let base = PathBuf::from(std::env::var_os("MS_TEST_CASEFOLD").expect("MS_TEST_CASEFOLD"));
        let tmp = TempDir::new_in(&base);
        let path = |name: &str| tmp.path().join(name);
        write(&path("probe"), "");
        assert!(path_exists(&path("PROBE")), "is case-sensitive");
        for dir in ["kamera", "handy", "ziel", "weg"] {
            fs::create_dir(path(dir)).unwrap();
        }
        // Two different photos whose names differ only in their case: "Ersetzen" means only the old one.
        write(&path("kamera/IMG_1.JPG"), "Kamera");
        write(&path("handy/img_1.jpg"), "Handy");
        write(&path("ziel/IMG_1.JPG"), "alt");
        let files = [path("kamera/IMG_1.JPG"), path("handy/img_1.jpg")];
        let report = move_files(&files, &path("ziel"), Conflict::Overwrite, &mut no_progress()).unwrap();
        let mut left: Vec<String> = fs::read_dir(path("ziel")).unwrap().map(|entry| read(&entry.unwrap().path())).collect();
        left.sort();
        assert_eq!(left, ["Handy", "Kamera"], "{report:?}");
        // A sidecar is only one, even if `.xmp` and `.XMP` both find it.
        write(&path("a.jpg"), "a");
        write(&path("a.xmp"), "meta");
        let report = move_files(&[path("a.jpg")], &path("weg"), Conflict::Skip, &mut no_progress()).unwrap();
        assert!(report.is_complete(), "{report:?}");
        let new = rename_file(&path("weg/a.jpg"), "b").unwrap();
        assert_eq!((read(&new), read(&path("weg/b.xmp"))), ("a".into(), "meta".into()));
        rename_file(&new, "B.jpg").unwrap();
        let mut names: Vec<_> = fs::read_dir(path("weg")).unwrap().map(|entry| entry.unwrap().file_name()).collect();
        names.sort();
        assert_eq!(names, ["B.jpg", "B.xmp"]);
    }

    /// The same folder through two drives (mounted twice, `\\nas` and `\\192.168…`). By hand:
    /// `unshare -Urm sh -c 'mount --bind X Y; MS_TEST_TWICE=X:Y …'`
    #[test]
    #[ignore]
    fn same_folder_on_two_drives() {
        let both = std::env::var("MS_TEST_TWICE").expect("MS_TEST_TWICE");
        let (one, two) = both.split_once(':').unwrap();
        let photo = Path::new(one).join("einzig.jpg");
        let again = Path::new(two).join("einzig.jpg");
        write(&photo, "einziges Exemplar");
        assert_eq!(read(&again), "einziges Exemplar");
        for conflict in [Conflict::Overwrite, Conflict::Rename, Conflict::Skip] {
            let report = move_files(std::slice::from_ref(&photo), Path::new(two), conflict, &mut no_progress()).unwrap();
            assert!(report.done.is_empty(), "{conflict:?}: {report:?}");
            assert_eq!(read(&photo), "einziges Exemplar");
        }
        assert!(!is_spare_copy(&photo, &again), "cleaning up the duplicates");
        let report = copy_files(std::slice::from_ref(&photo), Path::new(two), Conflict::Overwrite, &mut no_progress()).unwrap();
        assert!(report.done.is_empty(), "deleting the original is offered afterwards: {report:?}");
        fs::remove_file(&photo).unwrap();
        // Even if this cannot be noticed beforehand: never delete both names.
        write(&photo, "einziges Exemplar");
        assert!(move_by_copy(&photo, &again, true).is_err());
        assert_eq!(read(&photo), "einziges Exemplar");
        assert_eq!(fs::read_dir(one).unwrap().count(), 1);
        fs::remove_file(&photo).unwrap();
    }
}
