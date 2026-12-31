// The PC folder is mirrored into a NAS that exists only in memory. Files go to the NAS trash only when they are really gone from the PC.
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.AccessControl;
using System.Security.Principal;
using BccSync;

class FakeNas : IRemote
{
    public readonly Dictionary<string, Tuple<long, long>> Files = new Dictionary<string, Tuple<long, long>>(StringComparer.Ordinal);
    public readonly HashSet<string> Dirs = new HashSet<string>(StringComparer.Ordinal);
    public readonly List<string> Removed = new List<string>();
    static string Rel(string path) => path.Substring("PC/".Length);

    public Dictionary<string, Tuple<long, long>> Tree(string root, out List<string> dirs)
    {
        dirs = Dirs.ToList();
        return new Dictionary<string, Tuple<long, long>>(Files, StringComparer.Ordinal);
    }

    public void Upload(string remotePath, string file, long mtime)
    {
        var rel = Rel(remotePath);
        Files[rel] = Tuple.Create(new FileInfo(file).Length, mtime);
        for (int i = rel.LastIndexOf('/'); i > 0; i = rel.LastIndexOf('/', i - 1)) Dirs.Add(rel.Substring(0, i));
    }

    public void Remove(List<string> paths)
    {
        foreach (var rel in paths.Select(Rel))
        {
            Removed.Add(rel);
            foreach (var k in Files.Keys.Where(k => k == rel || k.StartsWith(rel + "/")).ToList()) Files.Remove(k);
            Dirs.RemoveWhere(d => d == rel || d.StartsWith(rel + "/"));
        }
    }
}

static class SyncTests
{
    static int bad;
    static FakeNas nas;

    static void Case(string name, Action<string> change, Action<string> undo, params string[] expected)
    {
        var root = Path.Combine(Path.GetTempPath(), "bcc-sync-" + Guid.NewGuid().ToString("N").Substring(0, 8));
        foreach (var f in new[] { "a.txt", "b/c.txt", "b/d/e.txt", "f.jpg" })
        {
            var path = Path.Combine(root, f.Replace('/', '\\'));
            Directory.CreateDirectory(Path.GetDirectoryName(path));
            File.WriteAllText(path, f);
            File.SetLastWriteTimeUtc(path, DateTime.UtcNow.AddHours(-1));
        }
        var pair = new Pair { Local = root, Remote = "PC", MirrorDeletes = true };
        nas = new FakeNas();
        try
        {
            Syncer.Run(pair, nas, false, () => false, _ => { });
            if (nas.Files.Count != 4) throw new Exception("first run: " + nas.Files.Count + " files");
            change(root);
            string text;
            try { text = Syncer.Run(pair, nas, false, () => false, _ => { }); } finally { undo?.Invoke(root); }
            var got = string.Join(", ", nas.Removed.OrderBy(x => x, StringComparer.Ordinal));
            var ok = got == string.Join(", ", expected);
            // once it can be seen again everything is as before
            nas.Removed.Clear();
            if (undo != null) { Syncer.Run(pair, nas, false, () => false, _ => { }); ok &= nas.Removed.Count == 0 && nas.Files.Count == 4 - expected.Length; }
            Console.WriteLine((ok ? "ok   " : "BAD  ") + name + (ok ? "" : ": removed [" + got + "], " + text + ", now " + nas.Files.Count + " files"));
            if (!ok) bad++;
        }
        catch (Exception e) { bad++; Console.WriteLine("BAD  " + name + ": " + e); }
        finally { Syncer.DeleteIndex(pair); Directory.Delete(root, true); }
    }

    static void Attr(string path, FileAttributes a, bool on) => File.SetAttributes(path, on ? File.GetAttributes(path) | a : File.GetAttributes(path) & ~a);

    static void Lock(string dir, bool on)
    {
        var rule = new FileSystemAccessRule(WindowsIdentity.GetCurrent().User, FileSystemRights.ListDirectory, AccessControlType.Deny);
        var s = Directory.GetAccessControl(dir);
        if (on) s.AddAccessRule(rule); else s.RemoveAccessRule(rule);
        Directory.SetAccessControl(dir, s);
        if (on) try { Directory.GetFiles(dir); throw new Exception("the folder can still be read"); } catch (UnauthorizedAccessException) { }
    }

    static int Main()
    {
        Directory.CreateDirectory(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "BCC-Sync"));    // the program makes it when it saves its settings
        Case("nothing changed", r => { }, null);
        Case("a deleted file goes", r => File.Delete(r + @"\a.txt"), null, "a.txt");
        Case("a deleted folder goes as a whole", r => Directory.Delete(r + @"\b", true), null, "b");
        Case("a hidden file stays", r => Attr(r + @"\a.txt", FileAttributes.Hidden, true), r => Attr(r + @"\a.txt", FileAttributes.Hidden, false));
        Case("a file moved to the cloud (offline) stays", r => Attr(r + @"\f.jpg", FileAttributes.Offline, true), r => Attr(r + @"\f.jpg", FileAttributes.Offline, false));
        Case("a hidden folder stays", r => Attr(r + @"\b", FileAttributes.Hidden, true), r => Attr(r + @"\b", FileAttributes.Hidden, false));
        Case("a folder that cannot be read stays", r => Lock(r + @"\b", true), r => Lock(r + @"\b", false));
        Case("a folder in it that cannot be read stays, the file next to it goes", r => { Lock(r + @"\b\d", true); File.Delete(r + @"\a.txt"); }, r => Lock(r + @"\b\d", false), "a.txt");
        Case("nothing can be read (permission, drive gone): everything stays", r => Lock(r, true), r => Lock(r, false));
        Case("names from the phone that Windows cannot have do not stop the sync", r => { foreach (var d in new[] { "x|y", "a:b", "\"q\"" }) { nas.Dirs.Add(d); nas.Files[d + "/z.jpg"] = Tuple.Create(1L, 1L); } File.Delete(r + @"\a.txt"); }, null, "a.txt");
        Case("somebody else's file keeps its folder", r => { nas.Files["b/phone.jpg"] = Tuple.Create(1L, 1L); Directory.Delete(r + @"\b", true); }, null, "b/c.txt", "b/d");
        Case("a file that is only spelled differently is not there twice", r => File.Move(r + @"\f.jpg", r + @"\F.JPG"), null, "f.jpg");
        Console.WriteLine(bad == 0 ? "ALL OK" : bad + " BAD");
        return bad;
    }
}
