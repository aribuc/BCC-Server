using System;
using System.Collections.Generic;
using System.IO;
using System.Numerics;
using System.Security.Cryptography;
using System.Web.Script.Serialization;
using BccSync;

/// <summary>BCC-Sync crypto against server/tests/vectors (same vectors as the apps and the website).</summary>
static class Tests
{
    static int failed;
    static void T(string name, Action fn)
    {
        try { fn(); Console.WriteLine("ok   " + name); }
        catch (Exception e) { failed++; Console.WriteLine("FAIL " + name + ": " + e.Message); }
    }
    static string Str(object o) => o is byte[] x ? E2e.Hex(x) : Convert.ToString(o);
    static void Eq(object a, object b, string what = "")
    {
        if (Str(a) != Str(b)) throw new Exception($"{what}: {Str(a)} != {Str(b)}");
    }
    static BigInteger Hx(string h) => E2e.ToBig(E2e.UnHex(h.Length % 2 == 1 ? "0" + h : h));
    static bool Throws(Action a) { try { a(); return false; } catch (CryptographicException) { return true; } }

    static int Main(string[] args)
    {
        var dir = args.Length > 0 ? args[0] : Path.Combine("..", "..", "server", "tests", "vectors");
        var js = new JavaScriptSerializer { MaxJsonLength = int.MaxValue };
        var st = js.Deserialize<Dictionary<string, Dictionary<string, object>>>(File.ReadAllText(Path.Combine(dir, "store.json")));
        var srpv = js.Deserialize<Dictionary<string, object>>(File.ReadAllText(Path.Combine(dir, "srp.json")));
        string S(string a, string b) => (string)st[a][b];
        var node = st["node"];
        long size = Convert.ToInt64(node["size"]);
        var pat = E2e.Utf8("BCC-E2E-");
        var content = new byte[size];
        for (long i = 0; i < size; i++) content[i] = pat[i % 8];

        T("public from scalar", () =>
        {
            Eq(E2e.B64(E2e.PublicFromScalar(E2e.UnB64(S("person", "d")))), S("person", "pub"));
            Eq(E2e.B64(E2e.PublicFromScalar(E2e.UnB64(S("space", "d")))), S("space", "pub"));
        });
        T("pkcs8", () =>
        {
            Eq(E2e.B64(E2e.ScalarFromPkcs8(E2e.UnB64(S("person", "pkcs8")))), S("person", "d"));
            Eq(E2e.B64(E2e.Pkcs8FromScalar(E2e.UnB64(S("person", "d")))), S("person", "pkcs8"));
        });
        T("space wrap + derived keys", () =>
        {
            var sk = SpaceKey.Unwrap(S("space", "id"), S("space", "wrap"), E2e.ScalarFromPkcs8(E2e.UnB64(S("person", "pkcs8"))));
            Eq(E2e.B64(sk.D), S("space", "d"));
            Eq(E2e.B64(sk.Kw), S("space", "kw"));
            Eq(E2e.B64(sk.Nk), S("space", "nk"));
            Eq(E2e.B64(sk.FpKey), S("space", "fp_key"));
        });
        T("file key rk + pub, meta, fp", () =>
        {
            var sk = new SpaceKey(S("space", "id"), E2e.UnB64(S("space", "d")));
            var id = S("node", "id");
            Eq(E2e.B64(sk.UnwrapFk(id, S("node", "fkwrap_rk"), "rk")), S("node", "fk"));
            Eq(E2e.B64(sk.UnwrapFk(id, S("node", "fkwrap_pub"), "pub")), S("node", "fk"));
            var fk = E2e.UnB64(S("node", "fk"));
            Eq(E2e.FromUtf8(E2e.Open(fk, S("node", "meta"), "meta:" + id)), S("node", "meta_plain"));
            Eq(E2e.Fp(sk.FpKey, E2e.UnHex(S("node", "sha256"))), S("node", "fp"));
            Eq(E2e.ChunksFor(size), node["chunks"]);
            Eq(E2e.RoundSize(size), node["size_rounded"]);
            Eq(E2e.B64(sk.UnwrapFk(id, sk.WrapFk(id, fk), "rk")), S("node", "fk"));
            Eq(Throws(() => sk.UnwrapFk("otherAAAAAAAAAAAAAA", S("node", "fkwrap_rk"), "rk")), true, "aad bound");
        });
        T("sha256 in pieces", () =>
        {
            using (var h = SHA256.Create())
            {
                for (int i = 0; i < content.Length; i += 1000003) h.TransformBlock(content, i, Math.Min(1000003, content.Length - i), null, 0);
                h.TransformFinalBlock(new byte[0], 0, 0);
                Eq(E2e.Hex(h.Hash), S("node", "sha256"));
            }
        });
        T("chunks", () =>
        {
            var fk = E2e.UnB64(S("node", "fk"));
            var prefix = E2e.UnB64(S("node", "prefix"));
            var id = S("node", "id");
            Eq(E2e.Hex(E2e.Sha256(E2e.ChunkSeal(fk, prefix, id, 0, false, content, E2e.Chunk))), S("node", "chunk0_sha256"));
            var tail = E2e.Slice(content, 2 * E2e.Chunk);
            Eq(E2e.Hex(E2e.ChunkOpen(fk, prefix, id, 2, true, E2e.UnB64(S("node", "chunk2")))), E2e.Hex(tail));
            Eq(E2e.B64(E2e.ChunkSeal(fk, prefix, id, 2, true, tail, tail.Length)), S("node", "chunk2"));
            Eq(Throws(() => E2e.ChunkOpen(fk, prefix, id, 2, false, E2e.UnB64(S("node", "chunk2")))), true, "last flag bound");
            Eq(E2e.Hex(E2e.OpenRaw(fk, E2e.UnB64(S("node", "thumb")), $"thumb:{id}:256")), "ffd8" + E2e.Hex(E2e.Utf8("thumb")) + "ffd9");
        });
        T("pairing + album + ecies", () =>
        {
            Eq(E2e.B64(E2e.EciesUnwrap(E2e.UnB64(S("pair", "device_d")), S("pair", "wrap"), E2e.InfoPair, "pair:" + S("pair", "code"))), S("pair", "mk"));
            Eq(E2e.FromUtf8(E2e.Open(E2e.UnB64(S("space", "nk")), S("album", "meta"), "album:" + S("album", "id"))), S("album", "name"));
            var d = E2e.NewScalar();
            var w = E2e.EciesWrap(E2e.PublicFromScalar(d), E2e.UnB64(S("pair", "mk")), E2e.InfoPair, "pair:X");
            Eq(E2e.B64(E2e.EciesUnwrap(d, w, E2e.InfoPair, "pair:X")), S("pair", "mk"));
            var badPub = E2e.PublicFromScalar(d);
            badPub[40] ^= 1;
            Eq(Throws(() => E2e.Ecdh(d, badPub)), true, "point not on curve refused");
        });
        T("srp", () =>
        {
            foreach (Dictionary<string, object> v in (System.Collections.ArrayList)srpv["cases"])
            {
                string g(string k) => (string)v[k];
                var salt = E2e.UnB64(g("salt"));
                int iter = Convert.ToInt32(v["iter"]);
                Eq(Srp.X(g("name"), g("pin"), salt, iter), Hx(g("x")), g("name") + " x");
                var p = Srp.Make(g("name"), g("pin"), salt, iter, Hx(g("B")), Hx(g("a")));
                Eq(p.A, Hx(g("A")), g("name") + " A");
                Eq(E2e.B64(p.Key), g("K"), g("name") + " K");
                Eq(E2e.B64(p.M1), g("M1"), g("name") + " M1");
                Eq(Srp.CheckM2(p, g("M2")), true, g("name") + " M2");
            }
        });
        T("recovery code", () => Eq(E2e.NormalizeCode("abcd-efgh-ijkl-mnop-qrst-uvwx"), "ABCDEFGH1JK1MN0PQRSTVVWX"));
        T("speed", () =>
        {
            var sw = System.Diagnostics.Stopwatch.StartNew();
            var d = E2e.NewScalar();
            for (int i = 0; i < 20; i++) E2e.PublicFromScalar(d);
            var ec = sw.ElapsedMilliseconds / 20.0;
            sw.Restart();
            var fk = E2e.NewKey();
            var pre = E2e.Random(8);
            for (int i = 0; i < 5; i++) E2e.ChunkSeal(fk, pre, "x", i, false, content, E2e.Chunk);
            Console.WriteLine($"     P-256 {ec:0.0} ms per key, AES-GCM {20.0 / Math.Max(0.001, sw.ElapsedMilliseconds / 1000.0):0} MB/s");
        });
        Console.WriteLine(failed == 0 ? "ALL OK" : failed + " FAILED");
        return failed == 0 ? 0 : 1;
    }
}
