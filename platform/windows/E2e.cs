using System;
using System.Linq;
using System.Numerics;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;

namespace BccSync
{
    /// <summary>
    /// End-to-end encryption of the BCC store, same format as the apps (E2e.kt) and the NAS website (crypto.ts):
    /// P-256 ECDH, AES-256-GCM, HKDF-SHA256, PBKDF2-HMAC-SHA256, base64url without padding,
    /// AES-GCM = nonce(12) || ct+tag, ECIES = ephemeral public key (65) || nonce || ct+tag.
    /// .NET Framework 4.8 has no raw ECDH and no AES-GCM class: P-256 is done with BigInteger, AES-GCM by Windows (BCrypt).
    /// Reference vectors: server/tests/vectors/store.json (windows/tests).
    /// </summary>
    public static class E2e
    {
        public const int Chunk = 4 * 1024 * 1024;
        public const string InfoSpace = "bcc-space-wrap-v1";
        public const string InfoPair = "bcc-pair-v1";
        public const string InfoFkPub = "bcc-fk-pub-v1";

        static readonly RandomNumberGenerator Rng = RandomNumberGenerator.Create();

        public static byte[] Random(int n) { var b = new byte[n]; lock (Rng) Rng.GetBytes(b); return b; }
        public static byte[] NewKey() => Random(32);
        public static string NewId() => B64(Random(16));
        public static byte[] Utf8(string s) => new UTF8Encoding(false).GetBytes(s);
        public static string FromUtf8(byte[] b) => new UTF8Encoding(false, true).GetString(b);

        public static byte[] Concat(params byte[][] parts)
        {
            var o = new byte[parts.Sum(p => p.Length)];
            int i = 0;
            foreach (var p in parts) { Buffer.BlockCopy(p, 0, o, i, p.Length); i += p.Length; }
            return o;
        }

        public static byte[] Slice(byte[] b, int start, int len = -1)
        {
            if (len < 0) len = b.Length - start;
            var o = new byte[len];
            Buffer.BlockCopy(b, start, o, 0, len);
            return o;
        }

        public static string B64(byte[] b) => Convert.ToBase64String(b).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        public static byte[] UnB64(string s)
        {
            var t = s.TrimEnd('=').Replace('-', '+').Replace('_', '/');
            return Convert.FromBase64String(t + new string('=', (4 - t.Length % 4) % 4));
        }
        public static string Hex(byte[] b) => string.Concat(b.Select(x => x.ToString("x2")));
        public static byte[] UnHex(string h)
        {
            var o = new byte[h.Length / 2];
            for (int i = 0; i < o.Length; i++) o[i] = Convert.ToByte(h.Substring(i * 2, 2), 16);
            return o;
        }
        public static bool Equal(byte[] a, byte[] b)
        {
            if (a.Length != b.Length) return false;
            int d = 0;
            for (int i = 0; i < a.Length; i++) d |= a[i] ^ b[i];
            return d == 0;
        }

        public static byte[] Sha256(byte[] b) { using (var h = SHA256.Create()) return h.ComputeHash(b); }

        // ------------------------------------------------------------------ AES-GCM (Windows BCrypt)
        public static byte[] SealRaw(byte[] key, byte[] plain, string aad, byte[] nonce = null)
        {
            nonce = nonce ?? Random(12);
            return Concat(nonce, Gcm.Encrypt(key, nonce, Utf8(aad), plain));
        }
        public static string Seal(byte[] key, byte[] plain, string aad) => B64(SealRaw(key, plain, aad));

        /// <summary>Throws CryptographicException when the key is wrong or the data was changed.</summary>
        public static byte[] OpenRaw(byte[] key, byte[] raw, string aad)
        {
            if (raw.Length <= 28) throw new CryptographicException("zu kurz");
            return Gcm.Decrypt(key, Slice(raw, 0, 12), Utf8(aad), raw, 12, raw.Length - 12);
        }
        public static byte[] Open(byte[] key, string sealedB64, string aad) => OpenRaw(key, UnB64(sealedB64), aad);

        // ------------------------------------------------------------------ KDFs
        public static byte[] Hmac(byte[] key, byte[] data) { using (var h = new HMACSHA256(key)) return h.ComputeHash(data); }

        /// <summary>HKDF-SHA256 with 32 zero bytes as salt, 32 bytes out.</summary>
        public static byte[] Hkdf(byte[] ikm, string info)
        {
            var prk = Hmac(new byte[32], ikm);
            return Hmac(prk, Concat(Utf8(info), new byte[] { 1 }));
        }

        public static byte[] Pbkdf2(byte[] password, byte[] salt, int rounds)
        {
            if (password.Length == 0) throw new ArgumentException("leeres Passwort");
            using (var k = new Rfc2898DeriveBytes(password, salt, rounds, HashAlgorithmName.SHA256)) return k.GetBytes(32);
        }
        public static byte[] Pbkdf2(string password, byte[] salt, int rounds) => Pbkdf2(Utf8(password), salt, rounds);

        // ------------------------------------------------------------------ P-256
        static readonly BigInteger P = Big("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff");
        static readonly BigInteger A = P - 3;
        static readonly BigInteger B = Big("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b");
        static readonly BigInteger N = Big("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551");
        static readonly BigInteger GX = Big("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296");
        static readonly BigInteger GY = Big("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5");

        static BigInteger Big(string hex) => BigInteger.Parse("0" + hex, System.Globalization.NumberStyles.HexNumber);
        /// <summary>Unsigned big-endian bytes -> number.</summary>
        public static BigInteger ToBig(byte[] b)
        {
            var le = new byte[b.Length + 1];
            for (int i = 0; i < b.Length; i++) le[i] = b[b.Length - 1 - i];
            return new BigInteger(le);
        }
        /// <summary>Number -> unsigned big-endian bytes of fixed length.</summary>
        public static byte[] Fixed(BigInteger n, int len)
        {
            var le = n.ToByteArray();
            var o = new byte[len];
            for (int i = 0; i < len && i < le.Length; i++) o[len - 1 - i] = le[i];
            for (int i = len; i < le.Length; i++) if (le[i] != 0) throw new ArgumentException("Zahl zu groß");
            return o;
        }
        static BigInteger Mod(BigInteger a, BigInteger m) { var r = a % m; return r.Sign < 0 ? r + m : r; }
        static BigInteger Inv(BigInteger a, BigInteger m) => BigInteger.ModPow(Mod(a, m), m - 2, m);   // m is prime

        // Jacobian coordinates (X, Y, Z); Z == 0 is the point at infinity
        struct Jp { public BigInteger X, Y, Z; }
        static readonly Jp Inf = new Jp { X = 1, Y = 1, Z = 0 };

        static Jp Double(Jp p)
        {
            if (p.Z.IsZero || p.Y.IsZero) return Inf;
            var y2 = Mod(p.Y * p.Y, P);
            var s = Mod(4 * p.X * y2, P);
            var z2 = Mod(p.Z * p.Z, P);
            var m = Mod(3 * (p.X - z2) * (p.X + z2), P);       // a = -3
            var x = Mod(m * m - 2 * s, P);
            var y = Mod(m * (s - x) - 8 * y2 * y2, P);
            var z = Mod(2 * p.Y * p.Z, P);
            return new Jp { X = x, Y = y, Z = z };
        }

        static Jp Add(Jp p, Jp q)
        {
            if (p.Z.IsZero) return q;
            if (q.Z.IsZero) return p;
            var z1 = Mod(p.Z * p.Z, P); var z2 = Mod(q.Z * q.Z, P);
            var u1 = Mod(p.X * z2, P); var u2 = Mod(q.X * z1, P);
            var s1 = Mod(p.Y * z2 * q.Z, P); var s2 = Mod(q.Y * z1 * p.Z, P);
            if (u1 == u2) return s1 == s2 ? Double(p) : Inf;
            var h = Mod(u2 - u1, P); var r = Mod(s2 - s1, P);
            var h2 = Mod(h * h, P); var h3 = Mod(h2 * h, P);
            var x = Mod(r * r - h3 - 2 * u1 * h2, P);
            var y = Mod(r * (u1 * h2 - x) - s1 * h3, P);
            var z = Mod(h * p.Z * q.Z, P);
            return new Jp { X = x, Y = y, Z = z };
        }

        static Tuple<BigInteger, BigInteger> Mul(BigInteger k, BigInteger x, BigInteger y)
        {
            // Montgomery ladder: the same steps for every bit of k
            Jp r0 = Inf, r1 = new Jp { X = x, Y = y, Z = 1 };
            for (int i = 255; i >= 0; i--)
            {
                if (((k >> i) & 1).IsOne) { r0 = Add(r0, r1); r1 = Double(r1); }
                else { r1 = Add(r0, r1); r0 = Double(r0); }
            }
            if (r0.Z.IsZero) throw new CryptographicException("ungültiger Schlüssel");
            var zi = Inv(r0.Z, P); var zi2 = Mod(zi * zi, P);
            return Tuple.Create(Mod(r0.X * zi2, P), Mod(r0.Y * zi2 * zi, P));
        }

        static BigInteger Scalar(byte[] d)
        {
            var k = ToBig(d);
            if (d.Length != 32 || k.IsZero || k >= N) throw new CryptographicException("ungültiger Schlüssel");
            return k;
        }

        /// <summary>Public key (0x04 || X || Y) of a private scalar d.</summary>
        public static byte[] PublicFromScalar(byte[] d)
        {
            var r = Mul(Scalar(d), GX, GY);
            return Concat(new byte[] { 4 }, Fixed(r.Item1, 32), Fixed(r.Item2, 32));
        }

        /// <summary>Checks that a raw public key is a point on P-256 (no attack with foreign points).</summary>
        static Tuple<BigInteger, BigInteger> Point(byte[] raw)
        {
            if (raw.Length != 65 || raw[0] != 4) throw new CryptographicException("kein P-256-Schlüssel");
            var x = ToBig(Slice(raw, 1, 32)); var y = ToBig(Slice(raw, 33, 32));
            if (x >= P || y >= P || Mod(y * y - (x * x * x + A * x + B), P) != 0) throw new CryptographicException("kein P-256-Schlüssel");
            return Tuple.Create(x, y);
        }

        public static byte[] Ecdh(byte[] d, byte[] pubRaw)
        {
            var q = Point(pubRaw);
            return Fixed(Mul(Scalar(d), q.Item1, q.Item2).Item1, 32);
        }

        public static byte[] NewScalar()
        {
            for (;;)
            {
                var d = Random(32);
                var k = ToBig(d);
                if (!k.IsZero && k < N) return d;
            }
        }

        /// <summary>The private scalar inside a PKCS#8 P-256 key (as made by WebCrypto / Android).</summary>
        public static byte[] ScalarFromPkcs8(byte[] der)
        {
            // ECPrivateKey: SEQUENCE { INTEGER 1, OCTET STRING (32) d, ... }
            for (int i = 0; i + 37 <= der.Length; i++)
                if (der[i] == 0x02 && der[i + 1] == 0x01 && der[i + 2] == 0x01 && der[i + 3] == 0x04 && der[i + 4] == 0x20)
                {
                    var d = Slice(der, i + 5, 32);
                    Scalar(d);
                    return d;
                }
            throw new CryptographicException("Schlüssel-Format unbekannt");
        }

        /// <summary>PKCS#8 of a scalar, the same bytes WebCrypto exports (with public key).</summary>
        public static byte[] Pkcs8FromScalar(byte[] d)
        {
            var pub = PublicFromScalar(d);
            var head = UnHex("308187020100301306072a8648ce3d020106082a8648ce3d030107046d306b0201010420");
            return Concat(head, d, UnHex("a144034200"), pub);
        }

        /// <summary>Wraps a key for the owner of <paramref name="recipient"/> (raw public key).</summary>
        public static string EciesWrap(byte[] recipient, byte[] key, string info, string aad, byte[] ephD = null, byte[] nonce = null)
        {
            ephD = ephD ?? NewScalar();
            var kek = Hkdf(Ecdh(ephD, recipient), info);
            return B64(Concat(PublicFromScalar(ephD), SealRaw(kek, key, aad, nonce)));
        }

        public static byte[] EciesUnwrap(byte[] d, string wrapped, string info, string aad)
        {
            var raw = UnB64(wrapped);
            if (raw.Length <= 65 + 28) throw new CryptographicException("zu kurz");
            var kek = Hkdf(Ecdh(d, Slice(raw, 0, 65)), info);
            return OpenRaw(kek, Slice(raw, 65), aad);
        }

        // ------------------------------------------------------------------ file content
        public static int ChunksFor(long size) => (int)((size + Chunk - 1) / Chunk);
        public static long RoundSize(long size) => (size + 4095) / 4096 * 4096;

        static byte[] ChunkNonce(byte[] prefix, int n)
        {
            var b = new byte[12];
            Buffer.BlockCopy(prefix, 0, b, 0, 8);
            b[8] = (byte)(n >> 24); b[9] = (byte)(n >> 16); b[10] = (byte)(n >> 8); b[11] = (byte)n;
            return b;
        }
        static string ChunkAad(string id, int n, bool last) => $"chunk:{id}:{n}:{(last ? 1 : 0)}";

        /// <summary>Encrypted chunk without nonce (it follows from the file's prefix and n).</summary>
        public static byte[] ChunkSeal(byte[] fk, byte[] prefix, string id, int n, bool last, byte[] plain, int len) =>
            Gcm.Encrypt(fk, ChunkNonce(prefix, n), Utf8(ChunkAad(id, n, last)), plain, 0, len);
        public static byte[] ChunkOpen(byte[] fk, byte[] prefix, string id, int n, bool last, byte[] sealedChunk) =>
            Gcm.Decrypt(fk, ChunkNonce(prefix, n), Utf8(ChunkAad(id, n, last)), sealedChunk, 0, sealedChunk.Length);

        /// <summary>Content fingerprint inside a space.</summary>
        public static string Fp(byte[] fpKey, byte[] sha) => Hex(Hmac(fpKey, sha));

        // ------------------------------------------------------------------ recovery code (same as the apps)
        const string CodeAlphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
        public static string NormalizeCode(string input)
        {
            var sb = new StringBuilder();
            foreach (var ch in (input ?? "").ToUpperInvariant())
            {
                if (!((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9'))) continue;
                sb.Append(ch == 'O' ? '0' : ch == 'I' || ch == 'L' ? '1' : ch == 'U' ? 'V' : ch);
            }
            return sb.ToString();
        }
        public static bool ValidCode(string c) => c.Length == 24 && c.All(ch => CodeAlphabet.IndexOf(ch) >= 0);
    }

    /// <summary>Key of one space (own:&lt;person&gt; or family), derived like SpaceKey in the apps.</summary>
    public class SpaceKey
    {
        public readonly string Id;
        public readonly byte[] D, Kw, Nk, FpKey;

        public SpaceKey(string id, byte[] d)
        {
            Id = id; D = d;
            Kw = E2e.Hkdf(d, "bcc-fk-wrap-v1");
            Nk = E2e.Hkdf(d, "bcc-rk-meta-v1");
            FpKey = E2e.Hkdf(d, "bcc-rk-fp-v1");
        }

        public static SpaceKey Unwrap(string id, string wrapped, byte[] personD) =>
            new SpaceKey(id, E2e.EciesUnwrap(personD, wrapped, E2e.InfoSpace, "space:" + id));

        public string WrapFk(string nodeId, byte[] fk) => E2e.Seal(Kw, fk, "node:" + nodeId);

        /// <summary>kind "pub" = wrapped by the server during the changeover.</summary>
        public byte[] UnwrapFk(string nodeId, string wrapped, string kind) =>
            kind == "pub" ? E2e.EciesUnwrap(D, wrapped, E2e.InfoFkPub, "node:" + nodeId) : E2e.Open(Kw, wrapped, "node:" + nodeId);
    }

    /// <summary>AES-256-GCM by Windows (bcrypt.dll), 12-byte nonce, 16-byte tag at the end.</summary>
    static class Gcm
    {
        const uint AuthTagMismatch = 0xC000A002;

        [StructLayout(LayoutKind.Sequential)]
        struct AuthInfo
        {
            public int cbSize, dwInfoVersion;
            public IntPtr pbNonce; public int cbNonce;
            public IntPtr pbAuthData; public int cbAuthData;
            public IntPtr pbTag; public int cbTag;
            public IntPtr pbMacContext; public int cbMacContext;
            public int cbAAD; public long cbData; public int dwFlags;
        }

        [DllImport("bcrypt.dll", CharSet = CharSet.Unicode)] static extern uint BCryptOpenAlgorithmProvider(out IntPtr h, string alg, string impl, int flags);
        [DllImport("bcrypt.dll", CharSet = CharSet.Unicode)] static extern uint BCryptSetProperty(IntPtr h, string prop, byte[] value, int len, int flags);
        [DllImport("bcrypt.dll")] static extern uint BCryptGenerateSymmetricKey(IntPtr alg, out IntPtr key, IntPtr obj, int objLen, byte[] secret, int len, int flags);
        [DllImport("bcrypt.dll")] static extern uint BCryptDestroyKey(IntPtr key);
        [DllImport("bcrypt.dll")] static extern uint BCryptEncrypt(IntPtr key, IntPtr input, int inLen, ref AuthInfo info, IntPtr iv, int ivLen, IntPtr output, int outLen, out int written, int flags);
        [DllImport("bcrypt.dll")] static extern uint BCryptDecrypt(IntPtr key, IntPtr input, int inLen, ref AuthInfo info, IntPtr iv, int ivLen, IntPtr output, int outLen, out int written, int flags);

        static readonly IntPtr Alg = OpenAlg();

        static IntPtr OpenAlg()
        {
            Check(BCryptOpenAlgorithmProvider(out var h, "AES", null, 0));
            var mode = Encoding.Unicode.GetBytes("ChainingModeGCM\0");
            Check(BCryptSetProperty(h, "ChainingMode", mode, mode.Length, 0));
            return h;
        }

        static void Check(uint st) { if (st != 0) throw new CryptographicException($"Windows-Verschlüsselung: Fehler 0x{st:X8}"); }

        public static byte[] Encrypt(byte[] key, byte[] nonce, byte[] aad, byte[] plain, int off = 0, int len = -1)
        {
            if (len < 0) len = plain.Length - off;
            var outp = new byte[len + 16];
            Run(key, nonce, aad, plain, off, len, outp, 0, outp, len, true);
            return outp;
        }

        /// <summary>data[off..off+len) = ciphertext || tag.</summary>
        public static byte[] Decrypt(byte[] key, byte[] nonce, byte[] aad, byte[] data, int off, int len)
        {
            if (len < 16) throw new CryptographicException("zu kurz");
            var outp = new byte[len - 16];
            Run(key, nonce, aad, data, off, len - 16, outp, 0, data, off + len - 16, false);
            return outp;
        }

        static void Run(byte[] key, byte[] nonce, byte[] aad, byte[] input, int inOff, int inLen, byte[] output, int outOff, byte[] tagBuf, int tagOff, bool enc)
        {
            if (key.Length != 32 || nonce.Length != 12) throw new CryptographicException("ungültiger Schlüssel");
            Check(BCryptGenerateSymmetricKey(Alg, out var hKey, IntPtr.Zero, 0, key, key.Length, 0));
            var hIn = GCHandle.Alloc(input, GCHandleType.Pinned);
            var hOut = GCHandle.Alloc(output, GCHandleType.Pinned);
            var hNonce = GCHandle.Alloc(nonce, GCHandleType.Pinned);
            var hAad = GCHandle.Alloc(aad, GCHandleType.Pinned);
            var hTag = GCHandle.Alloc(tagBuf, GCHandleType.Pinned);
            try
            {
                var info = new AuthInfo
                {
                    cbSize = Marshal.SizeOf(typeof(AuthInfo)), dwInfoVersion = 1,
                    pbNonce = hNonce.AddrOfPinnedObject(), cbNonce = 12,
                    pbAuthData = aad.Length > 0 ? hAad.AddrOfPinnedObject() : IntPtr.Zero, cbAuthData = aad.Length,
                    pbTag = hTag.AddrOfPinnedObject() + tagOff, cbTag = 16,
                };
                var pin = inLen > 0 ? hIn.AddrOfPinnedObject() + inOff : IntPtr.Zero;
                var pout = inLen > 0 ? hOut.AddrOfPinnedObject() + outOff : IntPtr.Zero;
                uint st = enc ? BCryptEncrypt(hKey, pin, inLen, ref info, IntPtr.Zero, 0, pout, inLen, out _, 0)
                              : BCryptDecrypt(hKey, pin, inLen, ref info, IntPtr.Zero, 0, pout, inLen, out _, 0);
                if (st == AuthTagMismatch) { Array.Clear(output, outOff, inLen); throw new CryptographicException("Daten passen nicht zum Schlüssel"); }
                Check(st);
            }
            finally
            {
                hIn.Free(); hOut.Free(); hNonce.Free(); hAad.Free(); hTag.Free();
                BCryptDestroyKey(hKey);
            }
        }
    }
}
