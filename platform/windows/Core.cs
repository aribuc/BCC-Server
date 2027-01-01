using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Net.Security;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace BccSync
{
    // ------------------------------------------------------------------ settings (%APPDATA%\BCC-Sync\config.json)
    public class Account
    {
        public string Name { get; set; }
        /// <summary>Login token, encrypted for the Windows user (DPAPI).</summary>
        public string Token { get; set; }
        public bool Expired { get; set; }
        /// <summary>"person" or "device" (family device: only syncs into its own family folder).</summary>
        public string Kind { get; set; } = "person";
        /// <summary>Family devices: their folder, e.g. "Familie/Familien-Laptop".</summary>
        public string Folder { get; set; }
        public bool IsDevice => Kind == "device";
        /// <summary>Random id of this PC for the account (list of devices in the BCC app).</summary>
        public string DeviceId { get; set; }
        /// <summary>Persons: master key of the BCC key, encrypted for the Windows user (DPAPI).</summary>
        public string Mk { get; set; }
        /// <summary>Family devices: own private key, encrypted for the Windows user (DPAPI).</summary>
        public string DevKey { get; set; }
        /// <summary>Set when the encrypted store is not ready on this PC (text for the window).</summary>
        public string KeyState { get; set; }
    }

    public class Pair
    {
        public string Id { get; set; } = Guid.NewGuid().ToString("N").Substring(0, 12);
        public string Account { get; set; }
        public string Local { get; set; }
        public string Remote { get; set; }
        public bool MirrorDeletes { get; set; }
        public long LastRun { get; set; }
        public string LastResult { get; set; } = "Not synchronised yet";
        public bool LastOk { get; set; } = true;
    }

    public class Config
    {
        public List<Account> Accounts { get; set; } = new List<Account>();
        public List<Pair> Pairs { get; set; } = new List<Pair>();
        public bool Paused { get; set; }
        /// <summary>User switched "start with Windows" off.</summary>
        public bool AutostartOff { get; set; }
        /// <summary>Server address in the home network (the router decides it); null = the first server.</summary>
        public string Server { get; set; }

        public static readonly string Dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "BCC-Sync");
        static string FilePath => Path.Combine(Dir, "config.json");
        static readonly object Lock = new object();

        public static Config Load()
        {
            lock (Lock)
            {
                try { return new JavaScriptSerializer().Deserialize<Config>(File.ReadAllText(FilePath)) ?? new Config(); }
                catch { return new Config(); }
            }
        }

        public void Save()
        {
            lock (Lock)
            {
                Directory.CreateDirectory(Dir);
                var tmp = FilePath + ".tmp";
                File.WriteAllText(tmp, new JavaScriptSerializer().Serialize(this), Encoding.UTF8);
                if (File.Exists(FilePath)) File.Replace(tmp, FilePath, null); else File.Move(tmp, FilePath);
            }
        }

        public static string Protect(string s) =>
            Convert.ToBase64String(ProtectedData.Protect(Encoding.UTF8.GetBytes(s), null, DataProtectionScope.CurrentUser));

        public static string Unprotect(string s)
        {
            try { return Encoding.UTF8.GetString(ProtectedData.Unprotect(Convert.FromBase64String(s), null, DataProtectionScope.CurrentUser)); }
            catch { return null; }
        }
    }

    // ------------------------------------------------------------------ server connection
    public class ApiException : Exception
    {
        public int Code;
        public ApiException(int code, string msg) : base(msg) { Code = code; }
    }

    public static partial class Api
    {
        public const string DefaultHost = "192.168.178.89";
        static string host;
        /// <summary>Server address, entered in the login dialog and kept in config.json.</summary>
        public static string Host
        {
            get { return host ?? (host = string.IsNullOrWhiteSpace(Config.Load().Server) ? DefaultHost : Config.Load().Server); }
            set { var c = Config.Load(); c.Server = value; c.Save(); host = value; }
        }
        public static string Base { get { return "https://" + Host + ":8443"; } }
        static readonly X509Certificate2 Root = LoadRoot();
        static readonly HttpClient Http = CreateClient();

        static X509Certificate2 LoadRoot()
        {
            using (var s = typeof(Api).Assembly.GetManifestResourceStream("bcc_root.crt"))
            using (var ms = new MemoryStream()) { s.CopyTo(ms); return new X509Certificate2(ms.ToArray()); }
        }

        /// <summary>Trusts ONLY the BCC root certificate built into the program.</summary>
        static bool CheckCert(HttpRequestMessage req, X509Certificate2 cert, X509Chain sent, SslPolicyErrors errors)
        {
            // Only certificates issued by the private BCC root are accepted, so the host name check is not needed
            // (Windows does not always match certificates for IP addresses).
            if (cert == null) return false;
            using (var chain = new X509Chain())
            {
                chain.ChainPolicy.RevocationMode = X509RevocationMode.NoCheck;
                chain.ChainPolicy.VerificationFlags = X509VerificationFlags.AllowUnknownCertificateAuthority;
                chain.ChainPolicy.ExtraStore.Add(Root);
                // the intermediate certificate the server sent along
                if (sent != null) foreach (var el in sent.ChainElements) chain.ChainPolicy.ExtraStore.Add(el.Certificate);
                if (!chain.Build(cert)) return false;
                var top = chain.ChainElements[chain.ChainElements.Count - 1].Certificate;
                return top.Thumbprint == Root.Thumbprint;
            }
        }

        static HttpClient CreateClient()
        {
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12 | (SecurityProtocolType)12288; // TLS 1.2 + 1.3
            var h = new HttpClientHandler { ServerCertificateCustomValidationCallback = CheckCert, UseCookies = false, AutomaticDecompression = DecompressionMethods.GZip };
            var c = new HttpClient(h) { Timeout = Timeout.InfiniteTimeSpan };
            c.DefaultRequestHeaders.Add("X-BCC-Request", "1");
            // shown in the administration under "Devices"
            c.DefaultRequestHeaders.TryAddWithoutValidation("User-Agent", $"BCC-Sync/1.0 (Windows; {Environment.MachineName})");
            return c;
        }

        static readonly JavaScriptSerializer Json = new JavaScriptSerializer { MaxJsonLength = int.MaxValue };

        static Dictionary<string, object> Send(HttpRequestMessage req, string token, int timeoutSec = 30)
        {
            if (token != null) req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            using (var cts = new CancellationTokenSource(TimeSpan.FromSeconds(timeoutSec)))
            using (var r = Http.SendAsync(req, cts.Token).GetAwaiter().GetResult())
            {
                var text = r.Content.ReadAsStringAsync().GetAwaiter().GetResult();
                Dictionary<string, object> data = null;
                try { data = Json.Deserialize<Dictionary<string, object>>(text); } catch { }
                if (!r.IsSuccessStatusCode)
                    throw new ApiException((int)r.StatusCode, data != null && data.ContainsKey("detail") && data["detail"] is string d ? d : $"Error {(int)r.StatusCode}");
                return data ?? new Dictionary<string, object>();
            }
        }

        static string Q(string s) => Uri.EscapeDataString(s);

        /// <summary>Old login (sends the PIN once; afterwards the verifier is stored and SRP is used).</summary>
        static Tuple<string, string, string> LoginOld(string name, string pin)
        {
            var body = Json.Serialize(new Dictionary<string, string> { ["name"] = name, ["password"] = pin });
            var d = Send(new HttpRequestMessage(HttpMethod.Post, Base + "/api/sync/login") { Content = new StringContent(body, Encoding.UTF8, "application/json") }, null);
            return Tuple.Create((string)d["token"], (string)d["kind"], d.ContainsKey("folder") ? d["folder"] as string : null);
        }

        /// <summary>JSON from the server without login (e.g. update information).</summary>
        public static Dictionary<string, object> GetJson(string url) => Send(new HttpRequestMessage(HttpMethod.Get, url), null);

        /// <summary>Download a file over the trusted connection.</summary>
        public static void Download(string url, string file)
        {
            using (var cts = new CancellationTokenSource(TimeSpan.FromMinutes(10)))
            using (var r = Http.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, cts.Token).GetAwaiter().GetResult())
            {
                if (!r.IsSuccessStatusCode) throw new ApiException((int)r.StatusCode, $"The download did not work ({(int)r.StatusCode})");
                using (var input = r.Content.ReadAsStreamAsync().GetAwaiter().GetResult())
                using (var output = File.Create(file)) input.CopyTo(output);
            }
        }
    }

    // ------------------------------------------------------------------ one sync run of one folder
    public static class Syncer
    {
        static readonly DateTime Epoch = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc);
        static readonly string[] SkipNames = { "desktop.ini", "thumbs.db", ".ds_store" };

        static bool Skip(FileInfo f)
        {
            var n = f.Name.ToLowerInvariant();
            if (SkipNames.Contains(n) || n.StartsWith("~$") || n.StartsWith(".~lock") || n.EndsWith(".tmp") || n.EndsWith(".crdownload") || n.EndsWith(".part")) return true;
            return (f.Attributes & (FileAttributes.Hidden | FileAttributes.System | FileAttributes.Temporary | FileAttributes.Offline)) != 0;
        }

        static string IndexPath(Pair p) => Path.Combine(Config.Dir, "index-" + p.Id + ".txt");

        /// <summary>Files this program uploaded before (only those may be deleted on the NAS).</summary>
        static HashSet<string> LoadIndex(Pair p)
        {
            try { return new HashSet<string>(File.ReadAllLines(IndexPath(p), Encoding.UTF8).Where(l => l.Length > 0), StringComparer.Ordinal); }
            catch { return new HashSet<string>(StringComparer.Ordinal); }
        }

        static void SaveIndex(Pair p, IEnumerable<string> rels) => File.WriteAllLines(IndexPath(p), rels, Encoding.UTF8);

        public static void DeleteIndex(Pair p) { try { File.Delete(IndexPath(p)); } catch { } }

        /// <summary>Mirror p.Local into the NAS folder p.Remote. Returns a short German result text.</summary>
        public static string Run(Pair p, IRemote remote, bool device, Func<bool> stop, Action<string> progress)
        {
            var root = new DirectoryInfo(p.Local);
            if (!root.Exists) throw new Exception("Folder not found on the PC: " + p.Local);
            var remoteRoot = p.Remote.Replace('\\', '/').Trim('/');

            // local files
            var local = new Dictionary<string, FileInfo>(StringComparer.Ordinal);
            var localDirs = new HashSet<string>(StringComparer.Ordinal);
            var unread = new List<string>();                                                    // folders Windows does not let us look into
            string Rel(FileSystemInfo e) => e.FullName.Length <= root.FullName.TrimEnd('\\').Length + 1 ? "" : e.FullName.Substring(root.FullName.TrimEnd('\\').Length + 1).Replace('\\', '/');
            var stack = new Stack<DirectoryInfo>();
            stack.Push(root);
            while (stack.Count > 0)
            {
                var d = stack.Pop();
                IEnumerable<FileSystemInfo> entries;
                try { entries = d.EnumerateFileSystemInfos(); } catch { unread.Add(Rel(d)); continue; }
                foreach (var e in entries)
                {
                    if (e is DirectoryInfo sub)
                    {
                        if ((sub.Attributes & (FileAttributes.Hidden | FileAttributes.System | FileAttributes.ReparsePoint)) == 0)
                        {
                            stack.Push(sub);
                            localDirs.Add(sub.FullName.Substring(root.FullName.TrimEnd('\\').Length + 1).Replace('\\', '/'));
                        }
                    }
                    else if (e is FileInfo f && !Skip(f))
                    {
                        local[f.FullName.Substring(root.FullName.TrimEnd('\\').Length + 1).Replace('\\', '/')] = f;
                    }
                }
            }

            var server = remote.Tree(remoteRoot, out var serverDirs);
            var index = LoadIndex(p);
            int up = 0, failed = 0, removed = 0;
            long bytesUp = 0;
            string lastError = null;
            var now = DateTime.UtcNow;

            var todo = local.Where(kv =>
            {
                var f = kv.Value;
                if ((now - f.LastWriteTimeUtc).TotalSeconds < 5) return false;         // still being written
                return !server.TryGetValue(kv.Key, out var s) || s.Item1 != f.Length || Math.Abs(s.Item2 - (long)(f.LastWriteTimeUtc - Epoch).TotalSeconds) > 2;
            }).ToList();

            foreach (var kv in todo)
            {
                if (stop()) break;
                progress($"{up + 1} of {todo.Count}: {kv.Value.Name}");
                try
                {
                    kv.Value.Refresh();
                    remote.Upload(remoteRoot + "/" + kv.Key, kv.Value.FullName, (long)(kv.Value.LastWriteTimeUtc - Epoch).TotalSeconds);
                    index.Add(kv.Key);
                    up++;
                    bytesUp += kv.Value.Length;
                }
                catch (ApiException e) when (e.Code == 401) { throw; }
                catch (ApiException e) when (e.Code == 507) { lastError = e.Message; failed++; break; }
                catch (Exception e) { lastError = kv.Key + ": " + e.Message; failed++; }
            }
            foreach (var k in local.Keys) if (server.ContainsKey(k)) index.Add(k);

            // deleted on the PC -> NAS trash. A deleted folder goes as a whole (one trash entry), but only if
            // everything in it came from this program (files someone else put there on the NAS are never deleted).
            // The synced folder itself is never deleted; safety stop on mass deletions (e.g. unplugged USB drive).
            // Still on the PC, only not in the list above: hidden, moved to a cloud (OneDrive), folder locked at the moment -> not deleted.
            var seen = new HashSet<string>(local.Keys.Concat(localDirs), StringComparer.OrdinalIgnoreCase);
            bool StillHere(string rel)
            {
                if (seen.Contains(rel)) return false;                                         // only spelled differently now: a.JPG -> a.jpg
                if (unread.Any(u => u == "" || rel == u || rel.StartsWith(u + "/", StringComparison.Ordinal))) return true;
                var path = root.FullName.TrimEnd('\\') + "\\" + rel.Replace('/', '\\');       // no Path.Combine: it throws on names Windows cannot have (a|b)
                return File.Exists(path) || Directory.Exists(path);
            }
            string warn = null;
            var gone = index.Where(k => !local.ContainsKey(k) && !StillHere(k)).ToList();
            var goneDirs = new List<string>();
            foreach (var dir in serverDirs.Where(x => !localDirs.Contains(x) && !StillHere(x)).OrderBy(x => x.Length))
            {
                if (goneDirs.Any(g => dir.StartsWith(g + "/", StringComparison.Ordinal))) continue;                     // parent goes already
                var inside = server.Keys.Where(k => k.StartsWith(dir + "/", StringComparison.Ordinal)).ToList();
                if (inside.All(index.Contains)) goneDirs.Add(dir);                              // empty or only ours
            }
            if (p.MirrorDeletes && !device && !stop() && (gone.Count > 0 || goneDirs.Count > 0))
            {
                if (gone.Count > 20 && gone.Count > index.Count / 2)
                    warn = $"{gone.Count} files are missing on the PC – to be safe nothing was deleted on the server.";
                else
                {
                    var files = gone.Where(k => server.ContainsKey(k) && !goneDirs.Any(g => k.StartsWith(g + "/", StringComparison.Ordinal)));
                    var existing = goneDirs.Concat(files).Select(k => remoteRoot + "/" + k).ToList();
                    for (int i = 0; i < existing.Count; i += 200) remote.Remove(existing.Skip(i).Take(200).ToList());
                    removed = gone.Count(k => server.ContainsKey(k));
                    if (goneDirs.Count > 0) warn = $"{goneDirs.Count} folders deleted on the server";
                    foreach (var k in gone) index.Remove(k);
                }
            }
            else if (!p.MirrorDeletes || device) foreach (var k in gone) index.Remove(k);
            SaveIndex(p, index);

            var sb = new StringBuilder();
            sb.Append(up == 0 && failed == 0 ? $"Up to date ({local.Count} files)" : $"{up} uploaded ({Fmt(bytesUp)})");
            if (removed > 0) sb.Append($", {removed} deleted on the server");
            if (failed > 0) sb.Append($", {failed} did not work – {lastError}");
            if (todo.Count > up + failed) sb.Append($", {todo.Count - up - failed} still open");
            if (warn != null) sb.Append(" – " + warn);
            return sb.ToString();
        }

        public static string Fmt(long n)
        {
            string[] u = { "B", "KB", "MB", "GB", "TB" };
            double v = n; int i = 0;
            while (v >= 1024 && i < u.Length - 1) { v /= 1024; i++; }
            return i == 0 ? $"{n} B" : $"{v:0.#} {u[i]}";
        }
    }
}
