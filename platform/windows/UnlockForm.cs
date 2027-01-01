using System;
using System.Drawing;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace BccSync
{
    /// <summary>
    /// Gives this PC the BCC key of a person once: pairing code for the BCC app (recommended) or the recovery code.
    /// Without it nothing can be uploaded into the encrypted NAS.
    /// </summary>
    class UnlockForm : Form
    {
        readonly Account acc;
        readonly string token;
        readonly Label code = new Label { AutoSize = true, Font = new Font("Consolas", 22f, FontStyle.Bold), Margin = new Padding(0, 6, 0, 2) };
        readonly Label wait = new Label { AutoSize = true, ForeColor = Color.DimGray, MaximumSize = new Size(440, 0) };
        readonly Button again = new Button { Text = "Show a new code", AutoSize = true, FlatStyle = FlatStyle.System, Visible = false };
        readonly TextBox rc = new TextBox { Width = 300, CharacterCasing = CharacterCasing.Upper };
        readonly Button rcOk = new Button { Text = "Approve", AutoSize = true, FlatStyle = FlatStyle.System };
        readonly Label error = new Label { AutoSize = true, ForeColor = Color.Firebrick, MaximumSize = new Size(440, 0) };
        readonly Timer timer = new Timer { Interval = 2500 };
        BccKeys.Pairing pairing;
        DateTime started;
        bool busy;

        public UnlockForm(Account a, string token)
        {
            acc = a; this.token = token;
            Text = $"Approve this PC – {a.Name}";
            Icon = Icons.App();
            Font = new Font("Segoe UI", 9.5f);
            AutoScaleMode = AutoScaleMode.Dpi;
            FormBorderStyle = FormBorderStyle.FixedDialog; MaximizeBox = false; MinimizeBox = false; ShowInTaskbar = false;
            StartPosition = FormStartPosition.CenterParent; AutoSize = true; AutoSizeMode = AutoSizeMode.GrowAndShrink; BackColor = Color.White;

            var p = new FlowLayoutPanel { FlowDirection = FlowDirection.TopDown, AutoSize = true, Padding = new Padding(16), WrapContents = false };
            Controls.Add(p);
            Label Text_(string t, bool bold = false) => new Label
            {
                AutoSize = true, Text = t, MaximumSize = new Size(440, 0), Margin = new Padding(0, bold ? 12 : 2, 0, 2),
                Font = bold ? new Font("Segoe UI Semibold", 10.5f) : Font,
            };
            p.Controls.Add(Text_("Your files on the server are end-to-end encrypted. So that BCC-Sync can upload them, this PC needs your BCC key once. The PIN is not enough for that – this is on purpose."));
            p.Controls.Add(Text_("With the BCC app (recommended)", true));
            p.Controls.Add(Text_("On the phone: Account › BCC key › “Pair a device” › “Type the code instead of scanning” and enter this code:"));
            p.Controls.Add(code);
            p.Controls.Add(wait);
            p.Controls.Add(again);
            p.Controls.Add(Text_("With the recovery code", true));
            p.Controls.Add(Text_("The code with 24 characters that you wrote down while setting up (hyphens and spaces do not matter)."));
            var row = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0, 4, 0, 0) };
            row.Controls.Add(rc); row.Controls.Add(rcOk);
            p.Controls.Add(row);
            p.Controls.Add(error);
            var close = new Button { Text = "Close", AutoSize = true, FlatStyle = FlatStyle.System, DialogResult = DialogResult.Cancel, Margin = new Padding(0, 14, 0, 0) };
            p.Controls.Add(close);
            CancelButton = close;
            AcceptButton = rcOk;

            again.Click += (s, e) => Start();
            rcOk.Click += async (s, e) =>
            {
                error.Text = ""; rcOk.Enabled = false; Cursor = Cursors.WaitCursor;
                var input = rc.Text;
                try { await Task.Run(() => BccKeys.UnlockWithCode(acc, token, input)); Done(); }
                catch (Exception ex) { error.Text = Message(ex); }
                finally { rcOk.Enabled = true; Cursor = Cursors.Default; }
            };
            timer.Tick += async (s, e) => await Poll();
            FormClosed += (s, e) => timer.Dispose();
            Shown += (s, e) => Start();
        }

        static string Message(Exception ex)
        {
            if (ex is ApiException || ex is LockedException) return ex.Message;
            while (ex.InnerException != null) ex = ex.InnerException;
            return "The server cannot be reached. Are you at home in the Wi-Fi, or is the VPN on? (" + ex.Message + ")";
        }

        async void Start()
        {
            timer.Stop();
            again.Visible = false;
            code.Text = "…"; wait.Text = "Making a code …";
            try
            {
                pairing = await Task.Run(() => BccKeys.StartPairing(acc, token));
                started = DateTime.Now;
                code.Text = pairing.Code.Substring(0, 4) + " " + pairing.Code.Substring(4);
                wait.Text = "Waiting for the approval in the BCC app … (the code is valid for 10 minutes)";
                timer.Start();
            }
            catch (Exception ex) { code.Text = "–"; wait.Text = Message(ex); again.Visible = true; }
        }

        async Task Poll()
        {
            if (busy || pairing == null) return;
            if (DateTime.Now - started > TimeSpan.FromMinutes(9.5))
            {
                timer.Stop(); code.Text = "–"; wait.Text = "The code has expired."; again.Visible = true;
                return;
            }
            busy = true;
            try { if (await Task.Run(() => BccKeys.PollPairing(acc, token, pairing))) Done(); }
            catch (Exception ex) { timer.Stop(); wait.Text = Message(ex); again.Visible = true; }
            finally { busy = false; }
        }

        void Done()
        {
            timer.Stop();
            MessageBox.Show(this, "This PC is approved. From now on BCC-Sync uploads encrypted.", "BCC-Sync", MessageBoxButtons.OK, MessageBoxIcon.Information);
            DialogResult = DialogResult.OK;
        }
    }
}
