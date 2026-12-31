using System;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Windows.Forms;

namespace BccSync
{
    /// <summary>Small settings window. Only exists while it is open (saves memory).</summary>
    class MainForm : Form
    {
        readonly TrayApp app;
        readonly ListView accounts = new ListView();
        readonly ListView pairs = new ListView();
        readonly Label status = new Label { AutoSize = true, ForeColor = Color.DimGray };
        readonly Timer refresh = new Timer { Interval = 1500 };

        public MainForm(TrayApp app)
        {
            this.app = app;
            Text = "BCC-Sync";
            Icon = Icons.App();
            Font = new Font("Segoe UI", 9.5f);
            AutoScaleMode = AutoScaleMode.Dpi;
            StartPosition = FormStartPosition.CenterScreen;
            MinimumSize = new Size(640, 480);
            Size = new Size(760, 540);
            BackColor = Color.White;

            var root = new TableLayoutPanel { Dock = DockStyle.Fill, Padding = new Padding(14), ColumnCount = 1, RowCount = 6 };
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            root.RowStyles.Add(new RowStyle(SizeType.Percent, 30));
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            root.RowStyles.Add(new RowStyle(SizeType.Percent, 70));
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            Controls.Add(root);

            // --- accounts
            root.Controls.Add(Header("Konten", "NAS-Konten auf diesem PC (Name + PIN wie auf der NAS-Website).",
                Btn("Konto hinzufügen", AddAccount), Btn("Neu anmelden", Relogin), Btn("Freigeben", Unlock), Btn("Entfernen", RemoveAccount)));
            Setup(accounts, ("Konto", 200), ("Status", 380));
            root.Controls.Add(accounts);

            // --- folders
            root.Controls.Add(Header("Ordner", "Diese PC-Ordner werden ins NAS hochgeladen – automatisch bei jeder Änderung.",
                Btn("Ordner hinzufügen", AddPair), Btn("Entfernen", RemovePair), Btn("Jetzt synchronisieren", () => app.SyncNow())));
            Setup(pairs, ("Ordner am PC", 200), ("Ziel im NAS", 160), ("Konto", 80), ("Letzter Stand", 260));
            pairs.DoubleClick += (s, e) => { if (pairs.SelectedItems.Count > 0) System.Diagnostics.Process.Start("explorer.exe", ((Pair)pairs.SelectedItems[0].Tag).Local); };
            root.Controls.Add(pairs);

            // --- options
            var opts = new FlowLayoutPanel { AutoSize = true, Dock = DockStyle.Fill, Margin = new Padding(0, 8, 0, 0) };
            var auto = new CheckBox { Text = "Mit Windows starten", AutoSize = true, Checked = Autostart.IsSet };
            auto.CheckedChanged += (s, e) => { Autostart.Set(auto.Checked); var c = Config.Load(); c.AutostartOff = !auto.Checked; c.Save(); };
            var paused = new CheckBox { Text = "Pausiert", AutoSize = true, Checked = Config.Load().Paused, Margin = new Padding(20, 3, 3, 3) };
            paused.CheckedChanged += (s, e) => app.SetPaused(paused.Checked);
            opts.Controls.Add(auto);
            opts.Controls.Add(paused);
            root.Controls.Add(opts);
            root.Controls.Add(status);

            app.Changed += Fill;
            refresh.Tick += (s, e) => Fill();
            refresh.Start();
            FormClosed += (s, e) => { app.Changed -= Fill; refresh.Dispose(); };
            Fill();
        }

        static Control Header(string title, string sub, params Button[] buttons)
        {
            var p = new TableLayoutPanel { AutoSize = true, Dock = DockStyle.Fill, ColumnCount = 2, Margin = new Padding(0, 8, 0, 4) };
            p.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            p.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            var text = new Label { AutoSize = true, Text = title, Font = new Font("Segoe UI Semibold", 12f) };
            var desc = new Label { AutoSize = true, Text = sub, ForeColor = Color.DimGray, MaximumSize = new Size(380, 0) };
            var left = new FlowLayoutPanel { AutoSize = true, FlowDirection = FlowDirection.TopDown, Dock = DockStyle.Fill };
            left.Controls.Add(text); left.Controls.Add(desc);
            var right = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Anchor = AnchorStyles.Right | AnchorStyles.Bottom };
            foreach (var b in buttons) right.Controls.Add(b);
            p.Controls.Add(left, 0, 0);
            p.Controls.Add(right, 1, 0);
            return p;
        }

        static Button Btn(string text, Action a)
        {
            var b = new Button { Text = text, AutoSize = true, FlatStyle = FlatStyle.System, Margin = new Padding(4, 0, 0, 0) };
            b.Click += (s, e) => a();
            return b;
        }

        static void Setup(ListView l, params (string, int)[] cols)
        {
            l.Dock = DockStyle.Fill; l.View = View.Details; l.FullRowSelect = true; l.MultiSelect = false; l.HideSelection = false;
            l.HeaderStyle = ColumnHeaderStyle.Nonclickable;
            foreach (var (t, w) in cols) l.Columns.Add(t, w);
        }

        void Fill()
        {
            if (IsDisposed) return;
            var c = Config.Load();
            var selA = accounts.SelectedItems.Count > 0 ? accounts.SelectedItems[0].Text : null;
            var selP = pairs.SelectedItems.Count > 0 ? ((Pair)pairs.SelectedItems[0].Tag).Id : null;
            accounts.BeginUpdate(); accounts.Items.Clear();
            foreach (var a in c.Accounts)
            {
                var kind = a.IsDevice ? $"Familien-Gerät · nur {a.Folder}" : "Person · eigene Dateien + Familie";
                var text = a.Expired ? "Anmeldung abgelaufen – „Neu anmelden“" : a.KeyState ?? "angemeldet · " + kind;
                var it = new ListViewItem(new[] { a.Name, text }) { Selected = a.Name == selA };
                if (a.Expired) it.ForeColor = Color.Firebrick;
                else if (a.KeyState != null) it.ForeColor = Color.DarkOrange;
                accounts.Items.Add(it);
            }
            accounts.EndUpdate();
            pairs.BeginUpdate(); pairs.Items.Clear();
            foreach (var p in c.Pairs)
            {
                var when = p.LastRun == 0 ? "" : DateTimeOffset.FromUnixTimeSeconds(p.LastRun).LocalDateTime.ToString("dd.MM. HH:mm") + " · ";
                var acc = c.Accounts.FirstOrDefault(a => a.Name == p.Account);
                var target = acc != null && acc.IsDevice ? acc.Folder + "/" + p.Remote : p.Remote;
                var it = new ListViewItem(new[] { p.Local, target, p.Account, when + p.LastResult }) { Tag = p, Selected = p.Id == selP };
                if (!p.LastOk) it.ForeColor = Color.Firebrick;
                pairs.Items.Add(it);
            }
            pairs.EndUpdate();
            status.Text = (c.Paused ? "Pausiert" : app.Status) + "   ·   Server " + Api.Base.Replace("https://", "");
        }

        // ------------------------------------------------------------------ accounts
        void AddAccount() => Login(null);
        void Relogin() { if (accounts.SelectedItems.Count > 0) Login(accounts.SelectedItems[0].Text); else Info("Bitte zuerst ein Konto auswählen."); }

        void Unlock()
        {
            if (accounts.SelectedItems.Count == 0) { Info("Bitte zuerst ein Konto auswählen."); return; }
            var a = Config.Load().Accounts.FirstOrDefault(x => x.Name == accounts.SelectedItems[0].Text);
            if (a == null) return;
            if (a.Expired) { Info("Bitte zuerst neu anmelden."); return; }
            if (a.IsDevice) { Info("Familien-Geräte schaltet eine Person in der BCC-App frei: beim nächsten Öffnen erscheint dort „Familiengerät freischalten?“. Danach geht es hier von selbst weiter."); return; }
            if (a.KeyState == null) { Info("Dieser PC braucht gerade keine Freigabe."); return; }
            if (a.DeviceId == null) { var c = Config.Load(); var ca = c.Accounts.First(x => x.Name == a.Name); a.DeviceId = BccKeys.EnsureDeviceId(ca); c.Save(); }
            using (var d = new UnlockForm(a, Config.Unprotect(a.Token)))
                if (d.ShowDialog(this) == DialogResult.OK) { app.SyncNow(); Fill(); }
        }

        void Login(string fixedName)
        {
            using (var d = new LoginDialog(fixedName))
            {
                if (d.ShowDialog(this) != DialogResult.OK) return;
                var c = Config.Load();
                var a = c.Accounts.FirstOrDefault(x => x.Name == d.UserName);
                if (a == null) c.Accounts.Add(a = new Account { Name = d.UserName });
                a.Token = Config.Protect(d.Token);
                a.DeviceId = d.DeviceId;
                if (a.Kind != d.Kind) { a.Mk = null; a.DevKey = null; }
                a.Kind = d.Kind;
                a.Folder = d.Folder;
                a.Expired = false;
                c.Save();
                app.SyncNow();
                Fill();
            }
        }

        void RemoveAccount()
        {
            if (accounts.SelectedItems.Count == 0) { Info("Bitte zuerst ein Konto auswählen."); return; }
            var name = accounts.SelectedItems[0].Text;
            var c = Config.Load();
            var used = c.Pairs.Count(p => p.Account == name);
            if (MessageBox.Show(this, $"Konto „{name}“ entfernen?" + (used > 0 ? $"\n\n{used} Ordner dieses Kontos werden nicht mehr synchronisiert. Auf dem NAS bleibt alles erhalten." : ""),
                "BCC-Sync", MessageBoxButtons.OKCancel, MessageBoxIcon.Question) != DialogResult.OK) return;
            foreach (var p in c.Pairs.Where(p => p.Account == name)) Syncer.DeleteIndex(p);
            c.Pairs.RemoveAll(p => p.Account == name);
            c.Accounts.RemoveAll(a => a.Name == name);
            c.Save();
            StoreRemote.DeleteCache(name);
            app.ReloadWatchers();
            Fill();
        }

        // ------------------------------------------------------------------ folders
        void AddPair()
        {
            var c = Config.Load();
            if (c.Accounts.Count == 0) { Info("Bitte zuerst ein Konto hinzufügen."); return; }
            using (var d = new PairDialog(c.Accounts.ToArray()))
            {
                if (d.ShowDialog(this) != DialogResult.OK) return;
                c = Config.Load();
                c.Pairs.Add(d.Result);
                c.Save();
                app.ReloadWatchers();
                app.SyncNow();
                Fill();
            }
        }

        void RemovePair()
        {
            if (pairs.SelectedItems.Count == 0) { Info("Bitte zuerst einen Ordner auswählen."); return; }
            var p = (Pair)pairs.SelectedItems[0].Tag;
            if (MessageBox.Show(this, $"„{p.Local}“ nicht mehr synchronisieren?\n\nAuf dem NAS und am PC bleibt alles erhalten.", "BCC-Sync",
                MessageBoxButtons.OKCancel, MessageBoxIcon.Question) != DialogResult.OK) return;
            var c = Config.Load();
            c.Pairs.RemoveAll(x => x.Id == p.Id);
            c.Save();
            Syncer.DeleteIndex(p);
            app.ReloadWatchers();
            Fill();
        }

        void Info(string text) => MessageBox.Show(this, text, "BCC-Sync", MessageBoxButtons.OK, MessageBoxIcon.Information);
    }

    // ------------------------------------------------------------------ dialogs
    class DialogBase : Form
    {
        protected readonly TableLayoutPanel Grid = new TableLayoutPanel { Dock = DockStyle.Fill, Padding = new Padding(14), ColumnCount = 2, AutoSize = true };
        protected readonly Label Error = new Label { AutoSize = true, ForeColor = Color.Firebrick, MaximumSize = new Size(420, 0) };
        protected readonly Button Ok = new Button { Text = "OK", AutoSize = true, FlatStyle = FlatStyle.System };

        public DialogBase(string title)
        {
            Text = title; Font = new Font("Segoe UI", 9.5f); AutoScaleMode = AutoScaleMode.Dpi;
            FormBorderStyle = FormBorderStyle.FixedDialog; MaximizeBox = false; MinimizeBox = false; ShowInTaskbar = false;
            StartPosition = FormStartPosition.CenterParent; AutoSize = true; AutoSizeMode = AutoSizeMode.GrowAndShrink; BackColor = Color.White;
            Grid.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            Grid.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 320));
            Controls.Add(Grid);
            AcceptButton = Ok;
        }

        protected void Row(string label, Control c)
        {
            Grid.Controls.Add(new Label { Text = label, AutoSize = true, Anchor = AnchorStyles.Left, Margin = new Padding(0, 8, 10, 4) });
            c.Dock = DockStyle.Fill; c.Margin = new Padding(0, 4, 0, 4);
            Grid.Controls.Add(c);
        }

        protected void Finish()
        {
            Grid.Controls.Add(new Label());
            Grid.Controls.Add(Error);
            var cancel = new Button { Text = "Abbrechen", AutoSize = true, FlatStyle = FlatStyle.System, DialogResult = DialogResult.Cancel };
            var buttons = new FlowLayoutPanel { AutoSize = true, FlowDirection = FlowDirection.RightToLeft, Dock = DockStyle.Fill };
            buttons.Controls.Add(cancel); buttons.Controls.Add(Ok);
            Grid.Controls.Add(new Label());
            Grid.Controls.Add(buttons);
            CancelButton = cancel;
        }
    }

    class LoginDialog : DialogBase
    {
        public string UserName, Token, Kind, Folder, DeviceId;
        readonly TextBox name = new TextBox(), pin = new TextBox { UseSystemPasswordChar = true }, server = new TextBox();

        public LoginDialog(string fixedName) : base(fixedName == null ? "Konto hinzufügen" : "Neu anmelden")
        {
            if (fixedName != null) { name.Text = fixedName; name.ReadOnly = true; }
            Row("Benutzername", name);
            Row("PIN / Passwort", pin);
            server.Text = Api.Host;
            Row("Server-Adresse", server);   // the router decides it - shown in its device list
            Ok.Text = "Anmelden";
            Finish();
            Ok.Click += (s, e) =>
            {
                Error.Text = ""; Ok.Enabled = false; Cursor = Cursors.WaitCursor;
                try
                {
                    var h = server.Text.Trim().Replace("https://", "").Replace("http://", "").TrimEnd('/').Split(':')[0];
                    if (!System.Text.RegularExpressions.Regex.IsMatch(h, "^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$"))
                        throw new ApiException(0, "Die Server-Adresse stimmt nicht (z. B. 192.168.178.89).");
                    if (h != Api.Host) Api.Host = h;
                    UserName = name.Text.Trim().ToLowerInvariant();
                    DeviceId = Config.Load().Accounts.FirstOrDefault(x => x.Name == UserName)?.DeviceId ?? E2e.NewId();
                    var r = Api.Login(UserName, pin.Text, DeviceId);
                    Token = r.Item1; Kind = r.Item2; Folder = r.Item3;
                    DialogResult = DialogResult.OK;
                }
                catch (ApiException ex) { Error.Text = ex.Message; }
                catch (Exception ex)
                {
                    var inner = ex; while (inner.InnerException != null) inner = inner.InnerException;
                    Error.Text = "Server " + Api.Host + " nicht erreichbar. Bist du im Heimnetz oder ist das VPN an?\nDie Adresse zeigt der Router in seiner Geräteliste.\n(" + inner.Message + ")";
                }
                finally { Ok.Enabled = true; Cursor = Cursors.Default; }
            };
            Shown += (s, e) => (fixedName == null ? name : pin).Focus();
        }
    }

    class PairDialog : DialogBase
    {
        public Pair Result;
        readonly ComboBox account = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList };
        readonly TextBox local = new TextBox { ReadOnly = true };
        readonly TextBox remote = new TextBox();
        readonly CheckBox mirror = new CheckBox { Text = "Am PC gelöschte Dateien auch auf dem NAS löschen\n(sie liegen dann 30 Tage im NAS-Papierkorb)", AutoSize = true };

        readonly Account[] accs;
        readonly Label hint = new Label { AutoSize = true, ForeColor = Color.DimGray, MaximumSize = new Size(320, 0) };

        public PairDialog(Account[] accounts) : base("Ordner hinzufügen")
        {
            accs = accounts;
            account.Items.AddRange(accounts.Select(a => (object)a.Name).ToArray());
            account.SelectedIndex = 0;
            Row("Konto", account);
            var pick = new Button { Text = "Ordner wählen …", AutoSize = true, FlatStyle = FlatStyle.System };
            var localRow = new TableLayoutPanel { ColumnCount = 2, AutoSize = true, Margin = Padding.Empty };
            localRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            localRow.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            local.Dock = DockStyle.Fill;
            localRow.Controls.Add(local); localRow.Controls.Add(pick);
            Row("Ordner am PC", localRow);
            Row("Ziel im NAS", remote);
            Grid.Controls.Add(new Label());
            Grid.Controls.Add(hint);
            Grid.Controls.Add(new Label());
            Grid.Controls.Add(mirror);
            Ok.Text = "Hinzufügen";
            Finish();
            account.SelectedIndexChanged += (s, e) => UpdateKind();
            UpdateKind();

            pick.Click += (s, e) =>
            {
                using (var f = new FolderBrowserDialog { Description = "Welcher Ordner soll ins NAS?", ShowNewFolderButton = false })
                {
                    if (f.ShowDialog(this) != DialogResult.OK) return;
                    local.Text = f.SelectedPath;
                    if (remote.Text.Length == 0) remote.Text = (Device ? "" : "PC/") + new DirectoryInfo(f.SelectedPath).Name.Replace(":", "");
                }
            };
            Ok.Click += (s, e) =>
            {
                var r = remote.Text.Replace('\\', '/').Trim().Trim('/');
                if (!Directory.Exists(local.Text)) { Error.Text = "Bitte einen Ordner am PC wählen."; return; }
                if (r.Length == 0 || r.Split('/').Any(x => x == ".." || x == "." || x.Length == 0) || (!Device && r.Equals("Familie", StringComparison.OrdinalIgnoreCase)))
                { Error.Text = "Bitte ein Ziel im NAS angeben, z. B. „PC/Dokumente“ oder „Familie/Familien-Laptop“."; return; }
                if (Config.Load().Pairs.Any(p => string.Equals(p.Local.TrimEnd('\\'), local.Text.TrimEnd('\\'), StringComparison.OrdinalIgnoreCase) && p.Account == (string)account.SelectedItem))
                { Error.Text = "Dieser Ordner wird für dieses Konto schon synchronisiert."; return; }
                Result = new Pair { Account = (string)account.SelectedItem, Local = local.Text, Remote = r, MirrorDeletes = mirror.Checked && !Device };
                DialogResult = DialogResult.OK;
            };
        }

        bool Device => accs.FirstOrDefault(a => a.Name == (string)account.SelectedItem)?.IsDevice == true;

        void UpdateKind()
        {
            var a = accs.FirstOrDefault(x => x.Name == (string)account.SelectedItem);
            if (Device)
            {
                hint.Text = $"Familien-Gerät: landet immer in „{a.Folder}/…“. Hier nur den Unterordner angeben, z. B. „Bilder“. "
                          + "Löschen am PC wird für Familien-Geräte nicht aufs NAS übertragen.";
                mirror.Checked = false; mirror.Enabled = false;
            }
            else
            {
                hint.Text = "z. B. „PC/Dokumente“ (eigene Dateien) oder „Familie/Urlaub“ (Familienordner). Fehlende Ordner werden angelegt.";
                mirror.Enabled = true;
            }
        }
    }
}
