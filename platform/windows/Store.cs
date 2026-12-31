using System;
using System.Collections;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

namespace BccSync
{
    // ------------------------------------------------------------------ JSON / bytes calls and login without PIN transfer
    public static partial class Api
    {
        static readonly JavaScriptSerializer J = new JavaScriptSerializer { MaxJsonLength = int.MaxValue };

        public static Dictionary<string, object> Call(HttpMethod method, string path, string token, object body = null, int timeoutSec = 60)
        {
            var req = new HttpRequestMessage(method, Base + path);
            if (body != null) req.Content = new StringContent(J.Serialize(body), Encoding.UTF8, "application/json");
            return Send(req, token, timeoutSec);
        }

        public static void PutBytes(string path, string token, byte[] data, int timeoutSec = 600)
        {
            var c = new ByteArrayContent(data);
            c.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
            Send(new HttpRequestMessage(HttpMethod.Put, Base + path) { Content = c }, token, timeoutSec);
        }

        /// <summary>
        /// Login for people and family devices: token, kind ("person"/"device"), folder of a device.
        /// SRP: the PIN never leaves the PC. Accounts without verifier log in the old way once and then store it.
        /// </summary>
        public static Tuple<string, string, string> Login(string name, string pin, string deviceId)
        {
            var st = Call(HttpMethod.Post, "/api/auth/srp/start", null, new Dictionary<string, object> { ["name"] = name, ["app"] = "sync" });
            if ((string)st["mode"] == "srp")
            {
                var p = Srp.Make(name, pin, E2e.UnB64((string)st["salt"]), Convert.ToInt32(st["iter"]), Srp.FromB64((string)st["B"]));
                var r = Call(HttpMethod.Post, "/api/auth/srp/finish", null, new Dictionary<string, object>
                    { ["sid"] = st["sid"], ["A"] = Srp.ToB64(p.A), ["M1"] = E2e.B64(p.M1), ["device"] = deviceId });
                if (!Srp.CheckM2(p, (string)r["M2"])) throw new ApiException(0, "Der Server konnte sich nicht ausweisen – Anmeldung abgebrochen.");
                return Tuple.Create((string)r["token"], (string)r["kind"], r.ContainsKey("folder") ? r["folder"] as string : null);
            }
            var old = LoginOld(name, pin);
            try { Call(HttpMethod.Post, "/api/auth/srp/register", old.Item1, Srp.Registration(name, pin)); } catch { /* next login again */ }
            return old;
        }
    }

    /// <summary>The place a sync pair writes to (the encrypted store).</summary>
    public interface IRemote
    {
        Dictionary<string, Tuple<long, long>> Tree(string root, out List<string> dirs);
        void Upload(string remotePath, string file, long mtime);
        void Remove(List<string> paths);
    }

    /// <summary>"Not ready for the encrypted store": the text says what the person has to do.</summary>
    public class LockedException : Exception { public LockedException(string m) : base(m) { } }

    // ------------------------------------------------------------------ keys of one account on this PC
    public static class BccKeys
    {
        public const string Family = "Familie";

        public static string DeviceName() => $"BCC-Sync auf {Environment.MachineName}";

        static Dictionary<string, object> Device(Account a, string pub = null)
        {
            var d = new Dictionary<string, object> { ["id"] = a.DeviceId, ["name"] = DeviceName() };
            if (pub != null) d["pub"] = pub;
            return d;
        }

        /// <summary>Makes sure the account has a device id on this PC (saved by the caller).</summary>
        public static string EnsureDeviceId(Account a) => a.DeviceId ?? (a.DeviceId = E2e.NewId());

        static byte[] Secret(string s) { var v = s == null ? null : Config.Unprotect(s); return v == null ? null : E2e.UnB64(v); }
        static string Protect(byte[] b) => Config.Protect(E2e.B64(b));

        /// <summary>
        /// The space keys this PC can open in the encrypted store.
        /// Throws LockedException when the PC has to be unlocked or approved first.
        /// </summary>
        public static Dictionary<string, SpaceKey> Load(Account a, string token)
        {
            var sp = Api.Call(HttpMethod.Get, "/api/store/spaces", token);
            var spaces = new Dictionary<string, SpaceKey>();
            byte[] d;
            if (a.IsDevice)
            {
                d = Secret(a.DevKey);
                if (d == null)
                {
                    d = E2e.NewScalar();
                    var c = Config.Load();
                    var ca = c.Accounts.FirstOrDefault(x => x.Name == a.Name);
                    if (ca == null) throw new LockedException("Konto nicht gefunden.");
                    ca.DevKey = a.DevKey = Protect(d);
                    c.Save();
                }
            }
            else
            {
                var me = Api.Call(HttpMethod.Get, "/api/keys/me", token);
                var keys = me["keys"] as Dictionary<string, object>;
                if (keys == null) throw new LockedException("Noch kein BCC-Schlüssel – bitte zuerst in der BCC-App einrichten.");
                var mk = Secret(a.Mk);
                d = null;
                if (mk != null) try { d = E2e.ScalarFromPkcs8(E2e.Open(mk, (string)keys["priv"], "priv")); } catch (CryptographicException) { }
                if (d == null) throw new LockedException("Gesperrt – diesen PC freigeben (Konto auswählen › „Freigeben“).");
                var devs = (me["devices"] as ArrayList ?? new ArrayList()).Cast<Dictionary<string, object>>();
                if (!devs.Any(x => (string)x["id"] == a.DeviceId))
                    Api.Call(HttpMethod.Put, "/api/keys", token, new Dictionary<string, object> { ["pub"] = keys["pub"], ["priv"] = keys["priv"], ["device"] = Device(a) });
            }
            foreach (Dictionary<string, object> s in (ArrayList)sp["spaces"])
            {
                SpaceKey sk;
                var id = (string)s["id"];
                try { sk = SpaceKey.Unwrap(id, (string)s["wrap"], d); } catch (CryptographicException) { continue; }
                if (E2e.B64(E2e.PublicFromScalar(sk.D)) != (string)s["pub"]) continue;        // does not belong to this space
                spaces[id] = sk;
            }
            if (a.IsDevice && !spaces.ContainsKey("family"))
            {
                Api.Call(HttpMethod.Post, "/api/store/devices/request", token, new Dictionary<string, object> { ["pub"] = E2e.B64(E2e.PublicFromScalar(d)) });
                throw new LockedException("Wartet auf Freischaltung – in der BCC-App erscheint „Familiengerät freischalten?“.");
            }
            return spaces;
        }

        // ---------------------------------------------------------------- unlock a person's PC
        public class Pairing { public string Code; internal byte[] D; }

        public static Pairing StartPairing(Account a, string token)
        {
            var d = E2e.NewScalar();
            var r = Api.Call(HttpMethod.Post, "/api/keys/pair", token, new Dictionary<string, object> { ["device"] = Device(a, E2e.B64(E2e.PublicFromScalar(d))) });
            return new Pairing { Code = (string)r["code"], D = d };
        }

        /// <summary>true once a paired device approved; the master key is then stored for this Windows user.</summary>
        public static bool PollPairing(Account a, string token, Pairing p)
        {
            var r = Api.Call(HttpMethod.Get, $"/api/keys/pair/{p.Code}/result", token);
            if (!r.ContainsKey("wrap") || r["wrap"] == null) return false;
            var mk = E2e.EciesUnwrap(p.D, (string)r["wrap"], E2e.InfoPair, "pair:" + p.Code);
            Keep(a, token, mk);
            return true;
        }

        public static void UnlockWithCode(Account a, string token, string input)
        {
            var code = E2e.NormalizeCode(input);
            var me = Api.Call(HttpMethod.Get, "/api/keys/me", token);
            var keys = me["keys"] as Dictionary<string, object>;
            if (keys == null) throw new LockedException("Noch kein BCC-Schlüssel – bitte zuerst in der BCC-App einrichten.");
            if (!E2e.ValidCode(code) || !(keys["mk_rc"] is string rcWrap) || !(keys["kdf"] is string kdf)) throw new LockedException("Code ungültig.");
            var rc = (Dictionary<string, object>)new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(kdf)["rc"];
            byte[] mk;
            try { mk = E2e.Open(E2e.Pbkdf2(code, E2e.UnB64((string)rc["salt"]), Convert.ToInt32(rc["rounds"])), rcWrap, "mk"); }
            catch (CryptographicException) { throw new LockedException("Code falsch."); }
            Keep(a, token, mk);
            Api.Call(HttpMethod.Put, "/api/keys", token, new Dictionary<string, object> { ["pub"] = keys["pub"], ["priv"] = keys["priv"], ["device"] = Device(a) });
        }

        static void Keep(Account a, string token, byte[] mk)
        {
            var keys = Api.Call(HttpMethod.Get, "/api/keys/me", token)["keys"] as Dictionary<string, object>;
            try { E2e.ScalarFromPkcs8(E2e.Open(mk, (string)keys["priv"], "priv")); }
            catch (Exception) { throw new LockedException("Der Schlüssel passt nicht."); }
            var c = Config.Load();
            var ca = c.Accounts.FirstOrDefault(x => x.Name == a.Name);
            if (ca == null) throw new LockedException("Konto nicht gefunden.");
            ca.Mk = a.Mk = Protect(mk);
            ca.KeyState = a.KeyState = null;
            c.Save();
            StoreRemote.Forget(a.Name);
        }
    }

    // ------------------------------------------------------------------ the encrypted store as a file tree
    /// <summary>
    /// Same paths as before: "x/y" = own files, "Familie/x" = family folder. Names, contents and previews are encrypted
    /// here before anything goes to the server (same format as the BCC app and the NAS website).
    /// </summary>
    public class StoreRemote : IRemote
    {
        class Node { public string Id, Space, Parent, Name; public bool Dir, Deleted; public long Size, Mtime, Updated; }

        class Feed
        {
            public long Seq, Purged;
            public Dictionary<string, Dictionary<string, object>> Raw = new Dictionary<string, Dictionary<string, object>>();
            public Dictionary<string, Node> Nodes = new Dictionary<string, Node>();
            public Dictionary<string, List<Node>> Kids;
            public HashSet<string> KeyIds = new HashSet<string>();
        }

        static readonly Dictionary<string, Feed> Feeds = new Dictionary<string, Feed>();
        static readonly object FeedLock = new object();

        readonly Account acc;
        readonly string token;
        readonly Dictionary<string, SpaceKey> spaces;
        readonly Feed feed;
        bool synced;

        StoreRemote(Account a, string token, Dictionary<string, SpaceKey> spaces)
        {
            acc = a; this.token = token; this.spaces = spaces;
            lock (FeedLock)
            {
                if (!Feeds.TryGetValue(a.Name, out feed) || !feed.KeyIds.SetEquals(spaces.Keys)) Feeds[a.Name] = feed = LoadFeed();
            }
        }

        /// <summary>The right remote for this account (old folders as long as the server keeps it there).</summary>
        public static IRemote For(Account a, string token)
        {
            if (a.DeviceId == null)
            {
                var c = Config.Load();
                var ca = c.Accounts.FirstOrDefault(x => x.Name == a.Name);
                if (ca != null) { a.DeviceId = BccKeys.EnsureDeviceId(ca); c.Save(); }
            }
            return new StoreRemote(a, token, BccKeys.Load(a, token));
        }

        public static void Forget(string account) { lock (FeedLock) Feeds.Remove(account); }
        public static void DeleteCache(string account) { Forget(account); try { File.Delete(FeedFile(account)); } catch { } }

        static string FeedFile(string account) => Path.Combine(Config.Dir, "store-" + account + ".json");
        string Own => "own:" + acc.Name;

        // ---------------------------------------------------------------- change feed (kept encrypted on disk)
        Feed LoadFeed()
        {
            var f = new Feed { KeyIds = new HashSet<string>(spaces.Keys) };
            try
            {
                var saved = new JavaScriptSerializer { MaxJsonLength = int.MaxValue }.Deserialize<Dictionary<string, object>>(File.ReadAllText(FeedFile(acc.Name)));
                f.Seq = Convert.ToInt64(saved["seq"]); f.Purged = Convert.ToInt64(saved["purged"]);
                Apply(f, ((ArrayList)saved["rows"]).Cast<Dictionary<string, object>>());
            }
            catch { f = new Feed { KeyIds = new HashSet<string>(spaces.Keys) }; }
            return f;
        }

        void SaveFeed()
        {
            var tmp = FeedFile(acc.Name) + ".tmp";
            File.WriteAllText(tmp, new JavaScriptSerializer { MaxJsonLength = int.MaxValue }.Serialize(new Dictionary<string, object>
                { ["seq"] = feed.Seq, ["purged"] = feed.Purged, ["rows"] = feed.Raw.Values.ToList() }), Encoding.UTF8);
            if (File.Exists(FeedFile(acc.Name))) File.Replace(tmp, FeedFile(acc.Name), null); else File.Move(tmp, FeedFile(acc.Name));
        }

        static string Str(object o) => o as string;
        static long Num(object o, long d = 0) => o == null ? d : Convert.ToInt64(o);

        Node Decrypt(Dictionary<string, object> r)
        {
            if (!spaces.TryGetValue(Str(r["space"]) ?? "", out var sk)) return null;
            var id = (string)r["id"];
            try
            {
                var fk = sk.UnwrapFk(id, (string)r["fkwrap"], Str(r.ContainsKey("fkwrap_kind") ? r["fkwrap_kind"] : null) ?? "rk");
                var m = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(E2e.FromUtf8(E2e.Open(fk, (string)r["meta"], "meta:" + id)));
                return new Node
                {
                    Id = id, Space = (string)r["space"], Parent = Str(r["parent"]), Dir = Str(r["kind"]) == "dir", Name = (string)m["n"],
                    Size = Num(m.ContainsKey("s") ? m["s"] : null), Mtime = Num(m.ContainsKey("m") ? m["m"] : null, Num(r["updated_at"])),
                    Deleted = r.ContainsKey("deleted_at") && r["deleted_at"] != null, Updated = Num(r["updated_at"]),
                };
            }
            catch (Exception) { return null; }
        }

        void Apply(Feed f, IEnumerable<Dictionary<string, object>> rows)
        {
            foreach (var r in rows)
            {
                var id = (string)r["id"];
                f.Raw[id] = r;
                var n = Decrypt(r);
                if (n != null) f.Nodes[id] = n; else f.Nodes.Remove(id);
            }
            f.Kids = null;
        }

        void Sync()
        {
            if (synced) return;
            var changed = false;
            for (;;)
            {
                var from = feed.Seq;
                var r = Api.Call(HttpMethod.Get, $"/api/store/changes?since={from}", token, null, 120);
                var purged = Num(r["purged"]);
                if (from > 0 && purged > feed.Purged)          // removed for good since my copy: build it again
                {
                    feed.Raw.Clear(); feed.Nodes.Clear(); feed.Kids = null; feed.Seq = 0; changed = true;
                    continue;
                }
                if (from == 0) feed.Purged = purged;
                var nodes = ((ArrayList)r["nodes"]).Cast<Dictionary<string, object>>().ToList();
                if (nodes.Count > 0) { Apply(feed, nodes); changed = true; }
                feed.Seq = Num(r["seq"]);
                if (!(r["more"] is bool more && more)) break;
            }
            if (changed) try { SaveFeed(); } catch { /* memory only */ }
            synced = true;
        }

        // ---------------------------------------------------------------- paths
        List<Node> Children(string space, string dir)
        {
            if (feed.Kids == null)
            {
                var m = new Dictionary<string, List<Node>>();
                foreach (var n in feed.Nodes.Values)
                {
                    if (n.Deleted) continue;
                    var k = n.Space + "\n" + (n.Parent ?? "");
                    if (!m.TryGetValue(k, out var l)) m[k] = l = new List<Node>();
                    l.Add(n);
                }
                feed.Kids = m;
            }
            return feed.Kids.TryGetValue(space + "\n" + (dir ?? ""), out var x) ? x : new List<Node>();
        }

        static Node Newest(IEnumerable<Node> l) => l.OrderByDescending(n => n.Updated).FirstOrDefault();

        string Full(string root)
        {
            var r = root.Replace('\\', '/').Trim('/');
            return acc.IsDevice ? (acc.Folder ?? "").Trim('/') + (r.Length > 0 ? "/" + r : "") : r;
        }

        /// <summary>(space, folder id) of a path; null when a folder on the way does not exist (yet).</summary>
        Tuple<string, string> Place(string path)
        {
            var parts = path.Split(new[] { '/' }, StringSplitOptions.RemoveEmptyEntries).ToList();
            var space = Own;
            if (parts.Count > 0 && parts[0] == BccKeys.Family) { space = "family"; parts.RemoveAt(0); }
            if (!spaces.ContainsKey(space)) throw new LockedException(space == "family" ? "Kein Zugang zum Familienordner." : "Kein Schlüssel für die eigenen Dateien.");
            string dir = null;
            foreach (var p in parts)
            {
                var d = Newest(Children(space, dir).Where(x => x.Dir && x.Name == p));
                if (d == null) return null;
                dir = d.Id;
            }
            return Tuple.Create(space, dir);
        }

        Dictionary<string, object> Body(string id, string space, string parent, bool dir, byte[] fk, Dictionary<string, object> meta, long size, int chunks, string fp)
        {
            var b = new Dictionary<string, object>
            {
                ["space"] = space, ["parent"] = parent, ["kind"] = dir ? "dir" : "file",
                ["meta"] = E2e.Seal(fk, E2e.Utf8(new JavaScriptSerializer().Serialize(meta)), "meta:" + id),
                ["fkwrap"] = spaces[space].WrapFk(id, fk), ["fkwrap_kind"] = "rk", ["size"] = dir ? 0 : E2e.RoundSize(size), ["chunks"] = chunks,
            };
            if (fp != null) b["fp"] = fp;
            return b;
        }

        static long Now => DateTimeOffset.UtcNow.ToUnixTimeSeconds();

        void Add(Node n) { feed.Nodes[n.Id] = n; feed.Kids = null; }

        Tuple<string, string> MkDirs(string path)
        {
            var parts = path.Split(new[] { '/' }, StringSplitOptions.RemoveEmptyEntries);
            var sofar = "";
            foreach (var p in parts)
            {
                var next = sofar.Length > 0 ? sofar + "/" + p : p;
                if (Place(next) == null)
                {
                    var parent = Place(sofar);
                    var id = E2e.NewId();
                    Api.Call(HttpMethod.Put, "/api/store/nodes/" + id, token,
                        Body(id, parent.Item1, parent.Item2, true, E2e.NewKey(), new Dictionary<string, object> { ["n"] = p, ["s"] = 0, ["m"] = Now }, 0, 0, null));
                    Add(new Node { Id = id, Space = parent.Item1, Parent = parent.Item2, Name = p, Dir = true, Mtime = Now, Updated = long.MaxValue });
                }
                sofar = next;
            }
            return Place(path);
        }

        // ---------------------------------------------------------------- IRemote
        public Dictionary<string, Tuple<long, long>> Tree(string root, out List<string> dirs)
        {
            Sync();
            var files = new Dictionary<string, Tuple<long, long>>(StringComparer.Ordinal);
            dirs = new List<string>();
            var start = Place(Full(root));
            if (start == null) return files;
            var todo = new Stack<Tuple<string, string>>();
            todo.Push(Tuple.Create(start.Item2, ""));
            while (todo.Count > 0)
            {
                var cur = todo.Pop();
                foreach (var g in Children(start.Item1, cur.Item1).GroupBy(n => (n.Dir ? "d" : "f") + n.Name))
                {
                    var n = Newest(g);
                    var rel = cur.Item2.Length > 0 ? cur.Item2 + "/" + n.Name : n.Name;
                    if (n.Dir)
                    {
                        // own top folder: the app folders are not part of a PC folder
                        if (start.Item2 == null && cur.Item2.Length == 0 && start.Item1 == Own && (n.Name == "Handy-Backup" || n.Name == "Galerie")) continue;
                        dirs.Add(rel);
                        todo.Push(Tuple.Create(n.Id, rel));
                    }
                    else files[rel] = Tuple.Create(n.Size, n.Mtime);
                }
            }
            return files;
        }

        public void Upload(string remotePath, string file, long mtime)
        {
            Sync();
            var full = Full(remotePath);
            var i = full.LastIndexOf('/');
            var dirPath = i < 0 ? "" : full.Substring(0, i);
            var name = full.Substring(i + 1);
            var pl = Place(dirPath) ?? MkDirs(dirPath);
            var sk = spaces[pl.Item1];

            using (var fs = new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 1024 * 1024, FileOptions.SequentialScan))
            {
                var size = fs.Length;
                var buf = new byte[E2e.Chunk];
                byte[] sha;
                using (var h = SHA256.Create())
                {
                    int n;
                    while ((n = ReadFull(fs, buf)) > 0) h.TransformBlock(buf, 0, n, null, 0);
                    h.TransformFinalBlock(buf, 0, 0);
                    sha = h.Hash;
                }
                if (fs.Length != size) throw new IOException("Die Datei hat sich beim Lesen geändert.");
                var chunks = E2e.ChunksFor(size);
                var id = E2e.NewId();
                var fk = E2e.NewKey();
                var prefix = E2e.Random(8);
                var mime = Mime(name);
                var meta = new Dictionary<string, object> { ["n"] = name, ["s"] = size, ["m"] = mtime };
                if (mime != null) meta["t"] = mime;
                meta["h"] = E2e.Hex(sha);
                meta["np"] = E2e.B64(prefix);
                Api.Call(HttpMethod.Put, "/api/store/nodes/" + id, token, Body(id, pl.Item1, pl.Item2, false, fk, meta, size, chunks, E2e.Fp(sk.FpKey, sha)));
                try
                {
                    foreach (var t in Previews(file, mime, size))
                        Api.PutBytes($"/api/store/nodes/{id}/thumbs/{t.Key}", token, E2e.SealRaw(fk, t.Value, $"thumb:{id}:{t.Key}"), 120);
                }
                catch (ApiException e) when (e.Code == 401) { throw; }
                catch (Exception) { /* no preview is no reason to fail */ }

                fs.Position = 0;
                using (var h = SHA256.Create())
                {
                    for (int c = 0; c < chunks; c++)
                    {
                        var n = ReadFull(fs, buf);
                        var expect = (int)Math.Min(E2e.Chunk, size - (long)c * E2e.Chunk);
                        if (n != expect) throw new IOException("Die Datei hat sich beim Hochladen geändert.");
                        h.TransformBlock(buf, 0, n, null, 0);
                        if (c == chunks - 1)
                        {
                            h.TransformFinalBlock(buf, 0, 0);
                            if (!E2e.Equal(h.Hash, sha)) throw new IOException("Die Datei hat sich beim Hochladen geändert.");
                        }
                        Api.PutBytes($"/api/store/nodes/{id}/chunks/{c}", token, E2e.ChunkSeal(fk, prefix, id, c, c == chunks - 1, buf, n));
                    }
                }
                Array.Clear(fk, 0, fk.Length);
                var old = Children(pl.Item1, pl.Item2).Where(x => !x.Dir && x.Name == name).Select(x => x.Id).ToList();
                Add(new Node { Id = id, Space = pl.Item1, Parent = pl.Item2, Name = name, Size = size, Mtime = mtime, Updated = long.MaxValue });
                if (old.Count > 0)      // replaced: the older version goes to the trash (30 days)
                {
                    Api.Call(HttpMethod.Post, "/api/store/delete", token, new Dictionary<string, object> { ["ids"] = old });
                    foreach (var o in old) if (feed.Nodes.TryGetValue(o, out var on)) on.Deleted = true;
                    feed.Kids = null;
                }
            }
        }

        public void Remove(List<string> paths)
        {
            Sync();
            var ids = new List<string>();
            foreach (var p in paths)
            {
                var full = Full(p);
                var i = full.LastIndexOf('/');
                var pl = Place(i < 0 ? "" : full.Substring(0, i));
                if (pl == null) continue;
                var name = full.Substring(i + 1);
                ids.AddRange(Children(pl.Item1, pl.Item2).Where(x => x.Name == name).Select(x => x.Id));
            }
            for (int i = 0; i < ids.Count; i += 1000)
            {
                var part = ids.Skip(i).Take(1000).ToList();
                Api.Call(HttpMethod.Post, "/api/store/delete", token, new Dictionary<string, object> { ["ids"] = part }, 120);
                foreach (var o in part) if (feed.Nodes.TryGetValue(o, out var on)) on.Deleted = true;
            }
            feed.Kids = null;
        }

        static int ReadFull(Stream s, byte[] buf)
        {
            int n = 0, r;
            while (n < buf.Length && (r = s.Read(buf, n, buf.Length - n)) > 0) n += r;
            return n;
        }

        // ---------------------------------------------------------------- type + previews (made here, before encrypting)
        static readonly Dictionary<string, string> Types = new Dictionary<string, string>
        {
            ["jpg"] = "image/jpeg", ["jpeg"] = "image/jpeg", ["png"] = "image/png", ["gif"] = "image/gif", ["bmp"] = "image/bmp",
            ["webp"] = "image/webp", ["heic"] = "image/heic", ["tif"] = "image/tiff", ["tiff"] = "image/tiff", ["svg"] = "image/svg+xml",
            ["mp4"] = "video/mp4", ["mov"] = "video/quicktime", ["mkv"] = "video/x-matroska", ["webm"] = "video/webm", ["avi"] = "video/x-msvideo",
            ["mp3"] = "audio/mpeg", ["m4a"] = "audio/mp4", ["wav"] = "audio/wav", ["flac"] = "audio/flac", ["ogg"] = "audio/ogg",
            ["pdf"] = "application/pdf", ["txt"] = "text/plain", ["csv"] = "text/csv", ["md"] = "text/markdown", ["json"] = "application/json",
            ["html"] = "text/html", ["xml"] = "application/xml", ["zip"] = "application/zip",
            ["doc"] = "application/msword", ["docx"] = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            ["xls"] = "application/vnd.ms-excel", ["xlsx"] = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            ["ppt"] = "application/vnd.ms-powerpoint", ["pptx"] = "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            ["odt"] = "application/vnd.oasis.opendocument.text", ["ods"] = "application/vnd.oasis.opendocument.spreadsheet",
        };

        static string Mime(string name)
        {
            var i = name.LastIndexOf('.');
            return i < 0 ? null : Types.TryGetValue(name.Substring(i + 1).ToLowerInvariant(), out var t) ? t : null;
        }

        /// <summary>JPEG previews 256 / 1024 (longest side) like the website makes them; turned like the photo says (EXIF).</summary>
        static Dictionary<int, byte[]> Previews(string file, string mime, long size)
        {
            var outp = new Dictionary<int, byte[]>();
            if (size > 80L * 1024 * 1024 || !(mime == "image/jpeg" || mime == "image/png" || mime == "image/gif" || mime == "image/bmp" || mime == "image/tiff")) return outp;
            using (var fs = File.OpenRead(file))
            using (var img = Image.FromStream(fs, false, false))
            {
                if (img.PropertyIdList.Contains(0x0112))
                {
                    var o = img.GetPropertyItem(0x0112).Value[0];
                    var rf = o == 3 ? RotateFlipType.Rotate180FlipNone : o == 6 ? RotateFlipType.Rotate90FlipNone : o == 8 ? RotateFlipType.Rotate270FlipNone
                        : o == 2 ? RotateFlipType.RotateNoneFlipX : o == 4 ? RotateFlipType.RotateNoneFlipY : o == 5 ? RotateFlipType.Rotate90FlipX
                        : o == 7 ? RotateFlipType.Rotate270FlipX : RotateFlipType.RotateNoneFlipNone;
                    if (rf != RotateFlipType.RotateNoneFlipNone) img.RotateFlip(rf);
                }
                var jpeg = ImageCodecInfo.GetImageEncoders().First(c => c.FormatID == ImageFormat.Jpeg.Guid);
                using (var ep = new EncoderParameters(1))
                {
                    ep.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 82L);
                    foreach (var s in new[] { 256, 1024 })
                    {
                        var f = Math.Min(1.0, s / (double)Math.Max(img.Width, img.Height));
                        int w = Math.Max(1, (int)Math.Round(img.Width * f)), h = Math.Max(1, (int)Math.Round(img.Height * f));
                        using (var bmp = new Bitmap(w, h, PixelFormat.Format24bppRgb))
                        using (var g = Graphics.FromImage(bmp))
                        using (var ms = new MemoryStream())
                        {
                            g.Clear(Color.White);
                            g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                            g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                            g.DrawImage(img, 0, 0, w, h);
                            bmp.Save(ms, jpeg, ep);
                            if (ms.Length <= 500 * 1024) outp[s] = ms.ToArray();
                        }
                    }
                }
            }
            return outp;
        }
    }
}
