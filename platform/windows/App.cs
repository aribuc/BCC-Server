using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

namespace BccSync
{
    static class Program
    {
        /// <summary>The running program (installed by the setup into "C:\Program Files\BCC-Sync").</summary>
        public static readonly string InstalledExe = Application.ExecutablePath;

        static void Crash(Exception e)
        {
            var file = Path.Combine(Config.Dir, "fehler.txt");
            try { Directory.CreateDirectory(Config.Dir); File.WriteAllText(file, DateTime.Now + Environment.NewLine + e); } catch { }
            MessageBox.Show($"BCC-Sync hatte einen Fehler:{Environment.NewLine}{Environment.NewLine}{e?.Message}{Environment.NewLine}{Environment.NewLine}Details: {file}",
                "BCC-Sync", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }

        [STAThread]
        static void Main(string[] args)
        {
            var autostart = args.Contains("--autostart");

            using (var mutex = new Mutex(true, "BCC-Sync-single", out bool first))
            using (var showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, "BCC-Sync-show"))
            {
                if (!first) { showEvent.Set(); return; }   // already running: open its window
                try { if (!Config.Load().AutostartOff) Autostart.Set(true); } catch { }      // always points to this exe
                Updater.Cleanup();
                Application.ThreadException += (s, e) => Crash(e.Exception);
                AppDomain.CurrentDomain.UnhandledException += (s, e) => Crash(e.ExceptionObject as Exception);
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                try { Process.GetCurrentProcess().PriorityClass = ProcessPriorityClass.BelowNormal; } catch { }
                var app = new TrayApp(autostart, args.Contains("--show"), showEvent);
                Application.Run(app);
            }
        }
    }

    /// <summary>Start with Windows (registry, current user, no admin).</summary>
    static class Autostart
    {
        const string Key = @"Software\Microsoft\Windows\CurrentVersion\Run";
        public static bool IsSet
        {
            get { using (var k = Registry.CurrentUser.OpenSubKey(Key)) return k?.GetValue("BCC-Sync") != null; }
        }
        public static void Set(bool on)
        {
            using (var k = Registry.CurrentUser.CreateSubKey(Key))
            {
                if (on) k.SetValue("BCC-Sync", $"\"{Program.InstalledExe}\" --autostart");
                else k.DeleteValue("BCC-Sync", false);
            }
        }
    }

    static class Native
    {
        [DllImport("kernel32.dll")] static extern IntPtr GetCurrentThread();
        [DllImport("kernel32.dll")] static extern bool SetThreadPriority(IntPtr t, int p);
        [DllImport("psapi.dll")] static extern bool EmptyWorkingSet(IntPtr p);
        /// <summary>Low CPU, disk and memory priority for the sync thread (Windows background mode).</summary>
        public static void BackgroundMode(bool on) => SetThreadPriority(GetCurrentThread(), on ? 0x00010000 : 0x00020000);
        /// <summary>Give unused memory back to Windows.</summary>
        public static void Trim()
        {
            GC.Collect();
            GC.WaitForPendingFinalizers();
            try { EmptyWorkingSet(Process.GetCurrentProcess().Handle); } catch { }
        }
    }

    /// <summary>Lives in the tray; one background thread does all syncing.</summary>
    class TrayApp : ApplicationContext
    {
        readonly NotifyIcon tray;
        readonly SynchronizationContext ui;
        readonly AutoResetEvent wake = new AutoResetEvent(false);
        readonly Dictionary<string, FileSystemWatcher> watchers = new Dictionary<string, FileSystemWatcher>();
        readonly HashSet<string> dirty = new HashSet<string>();
        volatile bool stopping, fullRun = true;
        DateTime lastFull = DateTime.MinValue, dueAt = DateTime.MinValue;
        MainForm form;
        ToolStripMenuItem updateItem;
        volatile Updater.Info pending;
        volatile bool balloonIsUpdate;

        /// <summary>Download (SHA-256 checked) and run the installer silently; it closes and restarts BCC-Sync.</summary>
        void InstallUpdate()
        {
            var u = pending;
            if (u == null) return;
            balloonIsUpdate = false;
            // never automatically: the user confirms in a window first
            var own = typeof(Updater).Assembly.GetName().Version;
            if (MessageBox.Show($"Für BCC-Sync gibt es ein Update.{Environment.NewLine}{Environment.NewLine}" +
                    $"Installiert: {own}{Environment.NewLine}Neu: {u.Version}{Environment.NewLine}{Environment.NewLine}" +
                    (u.Notes.Length > 0 ? $"Was ist neu:{Environment.NewLine}{u.Notes}{Environment.NewLine}{Environment.NewLine}" : "") +
                    "Jetzt installieren? BCC-Sync wird dafür kurz beendet und startet danach von selbst neu. " +
                    "Windows fragt anschließend nach der Erlaubnis (Administrator).",
                    "BCC-Sync Update", MessageBoxButtons.YesNo, MessageBoxIcon.Information, MessageBoxDefaultButton.Button1) != DialogResult.Yes)
            {
                balloonIsUpdate = true;      // can still be installed later (notification or tray menu)
                return;
            }
            new Thread(() =>
            {
                try
                {
                    var file = Updater.Download(u);
                    ui.Post(_ => tray.ShowBalloonTip(5000, "BCC-Sync", "Update wird installiert – BCC-Sync startet gleich neu.", ToolTipIcon.Info), null);
                    Process.Start(new ProcessStartInfo(file, "/S") { UseShellExecute = true, Verb = "runas" });
                }
                catch (System.ComponentModel.Win32Exception) { /* administrator prompt declined */ }
                catch (Exception e)
                {
                    ui.Post(_ => tray.ShowBalloonTip(8000, "BCC-Sync", "Update fehlgeschlagen: " + e.Message, ToolTipIcon.Warning), null);
                }
            }) { IsBackground = true }.Start();
        }
        public volatile string Status = "Bereit";
        public event Action Changed;

        public TrayApp(bool autostart, bool show, EventWaitHandle showEvent)
        {
            ui = SynchronizationContext.Current ?? new WindowsFormsSynchronizationContext();
            var menu = new ContextMenuStrip();
            menu.Items.Add("Öffnen", null, (s, e) => ShowForm());
            menu.Items.Add("Jetzt synchronisieren", null, (s, e) => SyncNow());
            var pause = new ToolStripMenuItem("Pausieren") { CheckOnClick = true, Checked = Config.Load().Paused };
            pause.CheckedChanged += (s, e) => SetPaused(pause.Checked);
            menu.Items.Add(pause);
            updateItem = new ToolStripMenuItem("Update installieren") { Visible = false };
            updateItem.Click += (s, e) => InstallUpdate();
            menu.Items.Add(updateItem);
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Beenden", null, (s, e) => Quit());
            tray = new NotifyIcon { Icon = Icons.App(), Text = "BCC-Sync", ContextMenuStrip = menu, Visible = true };
            tray.MouseClick += (s, e) => { if (e.Button == MouseButtons.Left) ShowForm(); };
            tray.BalloonTipClicked += (s, e) => { if (balloonIsUpdate) InstallUpdate(); };
            // look for updates 3 minutes after start, then twice a day
            new Thread(() =>
            {
                Thread.Sleep(TimeSpan.FromMinutes(autostart ? 3 : 0.2));
                while (!stopping)
                {
                    var u = Updater.Check();
                    if (u != null && (pending == null || pending.Version != u.Version))
                    {
                        pending = u;
                        ui.Post(_ =>
                        {
                            updateItem.Text = $"Update auf {u.Version} installieren"; updateItem.Visible = true;
                            balloonIsUpdate = true;
                            tray.ShowBalloonTip(15000, "BCC-Sync: Update verfügbar", (u.Notes.Length > 0 ? u.Notes + " – " : $"Version {u.Version} ist da. ") + "Hier klicken, um es zu installieren.", ToolTipIcon.Info);
                        }, null);
                    }
                    for (int i = 0; i < 12 * 60 && !stopping; i++) Thread.Sleep(60000);
                }
            }) { IsBackground = true, Priority = ThreadPriority.Lowest }.Start();

            ReloadWatchers();
            // after logging in to Windows: wait 2 minutes so the start of Windows stays fast
            if (autostart) dueAt = DateTime.Now.AddMinutes(2);
            new Thread(Worker) { IsBackground = true, Name = "sync", Priority = ThreadPriority.BelowNormal }.Start();
            new Thread(() => { while (!stopping) { if (showEvent.WaitOne(1000)) ui.Post(_ => ShowForm(), null); } }) { IsBackground = true }.Start();
            if (show || Config.Load().Pairs.Count == 0) ShowForm();
            else Native.Trim();
        }

        void ShowForm()
        {
            if (form == null || form.IsDisposed)
            {
                form = new MainForm(this);
                form.FormClosed += (s, e) => { form = null; Native.Trim(); };
            }
            form.Show();
            if (form.WindowState == FormWindowState.Minimized) form.WindowState = FormWindowState.Normal;
            form.Activate();
        }

        void Quit()
        {
            stopping = true;
            wake.Set();
            tray.Visible = false;
            foreach (var w in watchers.Values) w.Dispose();
            ExitThread();
        }

        public void SetPaused(bool paused)
        {
            var c = Config.Load(); c.Paused = paused; c.Save();
            Status = paused ? "Pausiert" : "Bereit";
            if (!paused) SyncNow();
            Notify();
        }

        public void SyncNow() { fullRun = true; dueAt = DateTime.MinValue; wake.Set(); }

        void Notify() => ui.Post(_ => { Changed?.Invoke(); tray.Text = ("BCC-Sync – " + Status).Substring(0, Math.Min(63, ("BCC-Sync – " + Status).Length)); }, null);

        /// <summary>One watcher per folder: changes are synced ~15 s later (several changes = one run).</summary>
        public void ReloadWatchers()
        {
            foreach (var w in watchers.Values) w.Dispose();
            watchers.Clear();
            foreach (var p in Config.Load().Pairs)
            {
                if (!Directory.Exists(p.Local)) continue;
                try
                {
                    var w = new FileSystemWatcher(p.Local) { IncludeSubdirectories = true, InternalBufferSize = 32 * 1024,
                        NotifyFilter = NotifyFilters.FileName | NotifyFilters.DirectoryName | NotifyFilters.LastWrite | NotifyFilters.Size };
                    var id = p.Id;
                    FileSystemEventHandler h = (s, e) => Touch(id);
                    w.Created += h; w.Changed += h; w.Deleted += h;
                    w.Renamed += (s, e) => Touch(id);
                    w.Error += (s, e) => Touch(id);   // buffer overflow: just sync the whole folder
                    w.EnableRaisingEvents = true;
                    watchers[p.Id] = w;
                }
                catch { }
            }
        }

        void Touch(string id)
        {
            lock (dirty) dirty.Add(id);
            var t = DateTime.Now.AddSeconds(10);
            if (dueAt < t) dueAt = t;
            wake.Set();
        }

        void Worker()
        {
            while (!stopping)
            {
                var wait = dueAt - DateTime.Now;   // wake up exactly when changes are due, at the latest after 30 s
                wake.WaitOne(wait > TimeSpan.Zero && wait < TimeSpan.FromSeconds(30) ? wait + TimeSpan.FromMilliseconds(300) : TimeSpan.FromSeconds(30));
                if (stopping) break;
                if (DateTime.Now - lastFull > TimeSpan.FromMinutes(30)) fullRun = true;   // safety net: full check every 30 min
                bool any; lock (dirty) any = dirty.Count > 0;
                if ((!fullRun && !any) || DateTime.Now < dueAt) continue;
                var cfg = Config.Load();
                if (cfg.Paused) continue;

                List<string> ids;
                lock (dirty) { ids = fullRun ? cfg.Pairs.Select(p => p.Id).ToList() : dirty.ToList(); dirty.Clear(); }
                if (fullRun) lastFull = DateTime.Now;
                fullRun = false;

                Native.BackgroundMode(true);
                var errors = 0;
                var remotes = new Dictionary<string, IRemote>();
                foreach (var id in ids)
                {
                    if (stopping) break;
                    var p = cfg.Pairs.FirstOrDefault(x => x.Id == id);
                    var acc = p == null ? null : cfg.Accounts.FirstOrDefault(a => a.Name == p.Account);
                    if (p == null || acc == null || acc.Expired) continue;
                    var token = Config.Unprotect(acc.Token);
                    string result; bool ok = true;
                    try
                    {
                        Status = $"Synchronisiere {Path.GetFileName(p.Local.TrimEnd('\\'))} …";
                        Notify();
                        if (!remotes.TryGetValue(acc.Name, out var remote)) remotes[acc.Name] = remote = OpenRemote(acc, token);
                        result = Syncer.Run(p, remote, acc.IsDevice, () => stopping, msg => { Status = $"{Path.GetFileName(p.Local.TrimEnd('\\'))}: {msg}"; Notify(); });
                        ok = !result.Contains("fehlgeschlagen");
                    }
                    catch (ApiException e) when (e.Code == 401)
                    {
                        ok = false; result = "Anmeldung abgelaufen – Konto neu anmelden.";
                        var c2 = Config.Load(); var a2 = c2.Accounts.FirstOrDefault(a => a.Name == acc.Name); if (a2 != null) { a2.Expired = true; c2.Save(); }
                        ui.Post(_ => tray.ShowBalloonTip(5000, "BCC-Sync", $"Die Anmeldung von „{acc.Name}“ ist abgelaufen. Bitte im Fenster neu anmelden.", ToolTipIcon.Warning), null);
                    }
                    catch (LockedException e) { ok = false; result = e.Message; }
                    catch (System.Net.Http.HttpRequestException) { ok = false; result = "Server nicht erreichbar – im Heimnetz oder mit VPN wird es erneut versucht."; }
                    catch (System.Threading.Tasks.TaskCanceledException) { ok = false; result = "Zeitüberschreitung – wird erneut versucht."; }
                    catch (Exception e) { ok = false; result = e.Message; }
                    if (!ok) errors++;
                    var c = Config.Load();
                    var cp = c.Pairs.FirstOrDefault(x => x.Id == id);
                    if (cp != null) { cp.LastRun = DateTimeOffset.UtcNow.ToUnixTimeSeconds(); cp.LastResult = result; cp.LastOk = ok; c.Save(); }
                }
                Native.BackgroundMode(false);
                Status = errors == 0 ? $"Aktuell · {DateTime.Now:HH:mm}" : $"{errors} Ordner mit Problemen · {DateTime.Now:HH:mm}";
                Notify();
                if (form == null) Native.Trim();
            }
        }

        /// <summary>Old folders or encrypted store; remembers for the window when this PC still has to be unlocked.</summary>
        IRemote OpenRemote(Account acc, string token)
        {
            try { var r = StoreRemote.For(acc, token); KeyState(acc.Name, null); return r; }
            catch (LockedException e) { KeyState(acc.Name, e.Message); throw; }
        }

        void KeyState(string account, string state)
        {
            var c = Config.Load();
            var a = c.Accounts.FirstOrDefault(x => x.Name == account);
            if (a == null || a.KeyState == state) return;
            a.KeyState = state;
            c.Save();
            if (state != null) ui.Post(_ => tray.ShowBalloonTip(8000, "BCC-Sync", $"„{account}“: {state}", ToolTipIcon.Info), null);
            Notify();
        }
    }

    /// <summary>Updates from the own server: https://SERVER/updates/windows.json {"version","sha256","url"}.</summary>
    static class Updater
    {
        public class Info { public Version Version; public string Sha256; public string Url; public string Notes = ""; }
        static readonly string Dir = Path.Combine(Path.GetTempPath(), "BCC-Sync-Update");

        /// <summary>Remove downloaded installers from earlier updates.</summary>
        public static void Cleanup() { try { if (Directory.Exists(Dir)) Directory.Delete(Dir, true); } catch { } }

        public static Info Check()
        {
            try
            {
                var d = Api.GetJson("https://" + Api.Host + "/updates/windows.json");
                var v = Version.Parse((string)d["version"]);
                var own = typeof(Updater).Assembly.GetName().Version;
                // small changes ("minor") give no notification - they come along with the next real update
                var popupFrom = d.ContainsKey("popupFrom") ? Version.Parse((string)d["popupFrom"]) : v;
                if (!(v > own && popupFrom > own)) return null;
                return new Info { Version = v, Sha256 = (string)d["sha256"], Url = "https://" + Api.Host + (string)d["url"],
                                  Notes = d.ContainsKey("notes") ? (string)d["notes"] ?? "" : "" };
            }
            catch { return null; }
        }

        public static string Download(Info u)
        {
            Directory.CreateDirectory(Dir);
            var file = Path.Combine(Dir, $"BCC-Sync-Setup-{u.Version}.exe");
            Api.Download(u.Url, file);
            string hash;
            using (var sha = System.Security.Cryptography.SHA256.Create())
            using (var f = File.OpenRead(file)) hash = BitConverter.ToString(sha.ComputeHash(f)).Replace("-", "");
            if (!hash.Equals(u.Sha256, StringComparison.OrdinalIgnoreCase)) { File.Delete(file); throw new Exception("Prüfsumme falsch – Update verworfen."); }
            return file;
        }
    }

    static class Icons
    {
        /// <summary>Tray icon drawn at runtime (blue square with a sync arrow) – no extra files.</summary>
        public static Icon App()
        {
            using (var bmp = new Bitmap(32, 32))
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                using (var path = Rounded(new Rectangle(1, 1, 30, 30), 7))
                using (var b = new SolidBrush(Color.FromArgb(37, 99, 235))) g.FillPath(b, path);
                using (var pen = new Pen(Color.White, 3f) { StartCap = LineCap.Round, EndCap = LineCap.Round })
                {
                    g.DrawArc(pen, 8, 8, 16, 16, 200, 250);
                    g.DrawLine(pen, 24, 10, 24, 16); g.DrawLine(pen, 24, 16, 18, 16);
                }
                return Icon.FromHandle(bmp.GetHicon());
            }
        }

        static GraphicsPath Rounded(Rectangle r, int rad)
        {
            var p = new GraphicsPath();
            p.AddArc(r.X, r.Y, rad * 2, rad * 2, 180, 90);
            p.AddArc(r.Right - rad * 2, r.Y, rad * 2, rad * 2, 270, 90);
            p.AddArc(r.Right - rad * 2, r.Bottom - rad * 2, rad * 2, rad * 2, 0, 90);
            p.AddArc(r.X, r.Bottom - rad * 2, rad * 2, rad * 2, 90, 90);
            p.CloseFigure();
            return p;
        }
    }
}
