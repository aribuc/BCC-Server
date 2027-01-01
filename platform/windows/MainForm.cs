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
            root.Controls.Add(Header("Accounts", "Accounts of the server on this PC (name + PIN as on its website).",
                Btn("Add an account", AddAccount), Btn("Sign in again", Relogin), Btn("Approve", Unlock), Btn("Remove", RemoveAccount)));
            Setup(accounts, ("Account", 200), ("Status", 380));
            root.Controls.Add(accounts);

            // --- folders
            root.Controls.Add(Header("Folder", "These folders of the PC are uploaded to the server – automatically with every change.",
                Btn("Add a folder", AddPair), Btn("Remove", RemovePair), Btn("Synchronise now", () => app.SyncNow())));
            Setup(pairs, ("Folder on the PC", 200), ("Target on the server", 160), ("Account", 80), ("Last result", 260));
            pairs.DoubleClick += (s, e) => { if (pairs.SelectedItems.Count > 0) System.Diagnostics.Process.Start("explorer.exe", ((Pair)pairs.SelectedItems[0].Tag).Local); };
            root.Controls.Add(pairs);

            // --- options
            var opts = new FlowLayoutPanel { AutoSize = true, Dock = DockStyle.Fill, Margin = new Padding(0, 8, 0, 0) };
            var auto = new CheckBox { Text = "Start with Windows", AutoSize = true, Checked = Autostart.IsSet };
            auto.CheckedChanged += (s, e) => { Autostart.Set(auto.Checked); var c = Config.Load(); c.AutostartOff = !auto.Checked; c.Save(); };
            var paused = new CheckBox { Text = "Paused", AutoSize = true, Checked = Config.Load().Paused, Margin = new Padding(20, 3, 3, 3) };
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
                var kind = a.IsDevice ? $"Family device · only {a.Folder}" : "Person · own files + family";
                var text = a.Expired ? "Sign-in expired – “Sign in again”" : a.KeyState ?? "signed in · " + kind;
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
            status.Text = (c.Paused ? "Paused" : app.Status) + "   ·   Server " + Api.Base.Replace("https://", "");
        }

        // ------------------------------------------------------------------ accounts
        void AddAccount() => Login(null);
        void Relogin() { if (accounts.SelectedItems.Count > 0) Login(accounts.SelectedItems[0].Text); else Info("Please choose an account first."); }

        void Unlock()
        {
            if (accounts.SelectedItems.Count == 0) { Info("Please choose an account first."); return; }
            var a = Config.Load().Accounts.FirstOrDefault(x => x.Name == accounts.SelectedItems[0].Text);
            if (a == null) return;
            if (a.Expired) { Info("Please sign in again first."); return; }
            if (a.IsDevice) { Info("A person approves family devices in the BCC app: the next time it is opened, “Approve the family device?” appears there. After that it goes on here by itself."); return; }
            if (a.KeyState == null) { Info("This PC needs no approval right now."); return; }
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
            if (accounts.SelectedItems.Count == 0) { Info("Please choose an account first."); return; }
            var name = accounts.SelectedItems[0].Text;
            var c = Config.Load();
            var used = c.Pairs.Count(p => p.Account == name);
            if (MessageBox.Show(this, $"Remove the account “{name}”?" + (used > 0 ? $"\n\n{used} folders of this account are no longer synchronised. Everything stays on the server." : ""),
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
            if (c.Accounts.Count == 0) { Info("Please add an account first."); return; }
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
            if (pairs.SelectedItems.Count == 0) { Info("Please choose a folder first."); return; }
            var p = (Pair)pairs.SelectedItems[0].Tag;
            if (MessageBox.Show(this, $"No longer synchronise “{p.Local}”?\n\nEverything stays on the server and on the PC.", "BCC-Sync",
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
            var cancel = new Button { Text = "Cancel", AutoSize = true, FlatStyle = FlatStyle.System, DialogResult = DialogResult.Cancel };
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

        public LoginDialog(string fixedName) : base(fixedName == null ? "Add an account" : "Sign in again")
        {
            if (fixedName != null) { name.Text = fixedName; name.ReadOnly = true; }
            Row("User name", name);
            Row("PIN / password", pin);
            server.Text = Api.Host;
            Row("Server address", server);   // the router decides it - shown in its device list
            Ok.Text = "Sign in";
            Finish();
            Ok.Click += (s, e) =>
            {
                Error.Text = ""; Ok.Enabled = false; Cursor = Cursors.WaitCursor;
                try
                {
                    var h = server.Text.Trim().Replace("https://", "").Replace("http://", "").TrimEnd('/').Split(':')[0];
                    if (!System.Text.RegularExpressions.Regex.IsMatch(h, "^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$"))
                        throw new ApiException(0, "The address of the server is not right (for example 192.168.178.20).");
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
                    Error.Text = "The server " + Api.Host + " cannot be reached. Are you at home in the Wi-Fi, or is the VPN on?\nThe router shows the address in its list of devices.\n(" + inner.Message + ")";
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
        readonly CheckBox mirror = new CheckBox { Text = "Files deleted on the PC are deleted on the server too\n(they then lie in its trash for 30 days)", AutoSize = true };

        readonly Account[] accs;
        readonly Label hint = new Label { AutoSize = true, ForeColor = Color.DimGray, MaximumSize = new Size(320, 0) };

        public PairDialog(Account[] accounts) : base("Add a folder")
        {
            accs = accounts;
            account.Items.AddRange(accounts.Select(a => (object)a.Name).ToArray());
            account.SelectedIndex = 0;
            Row("Account", account);
            var pick = new Button { Text = "Choose a folder …", AutoSize = true, FlatStyle = FlatStyle.System };
            var localRow = new TableLayoutPanel { ColumnCount = 2, AutoSize = true, Margin = Padding.Empty };
            localRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            localRow.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            local.Dock = DockStyle.Fill;
            localRow.Controls.Add(local); localRow.Controls.Add(pick);
            Row("Folder on the PC", localRow);
            Row("Target on the server", remote);
            Grid.Controls.Add(new Label());
            Grid.Controls.Add(hint);
            Grid.Controls.Add(new Label());
            Grid.Controls.Add(mirror);
            Ok.Text = "Add";
            Finish();
            account.SelectedIndexChanged += (s, e) => UpdateKind();
            UpdateKind();

            pick.Click += (s, e) =>
            {
                using (var f = new FolderBrowserDialog { Description = "Which folder should go to the server?", ShowNewFolderButton = false })
                {
                    if (f.ShowDialog(this) != DialogResult.OK) return;
                    local.Text = f.SelectedPath;
                    if (remote.Text.Length == 0) remote.Text = (Device ? "" : "PC/") + new DirectoryInfo(f.SelectedPath).Name.Replace(":", "");
                }
            };
            Ok.Click += (s, e) =>
            {
                var r = remote.Text.Replace('\\', '/').Trim().Trim('/');
                if (!Directory.Exists(local.Text)) { Error.Text = "Please choose a folder on the PC."; return; }
                if (r.Length == 0 || r.Split('/').Any(x => x == ".." || x == "." || x.Length == 0) || (!Device && r.Equals("Familie", StringComparison.OrdinalIgnoreCase)))
                { Error.Text = "Please name a target on the server, for example “PC/Documents” or “Familie/Family laptop”."; return; }
                if (Config.Load().Pairs.Any(p => string.Equals(p.Local.TrimEnd('\\'), local.Text.TrimEnd('\\'), StringComparison.OrdinalIgnoreCase) && p.Account == (string)account.SelectedItem))
                { Error.Text = "This folder is already synchronised for this account."; return; }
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
                hint.Text = $"Family device: always ends up in “{a.Folder}/…”. Only name the subfolder here, for example “Pictures”. "
                          + "Deleting on the PC is not passed on to the server for family devices.";
                mirror.Checked = false; mirror.Enabled = false;
            }
            else
            {
                hint.Text = "For example “PC/Documents” (own files) or “Familie/Holiday” (family folder). Missing folders are created.";
                mirror.Enabled = true;
            }
        }
    }
}
