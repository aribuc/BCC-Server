using System;
using System.Numerics;
using System.Security.Cryptography;

namespace BccSync
{
    /// <summary>
    /// SRP-6a client: proves the PIN to the server without sending it (server/bcc/srp.py, vectors server/tests/vectors/srp.json).
    /// RFC 5054 3072-bit group, g = 5, SHA-256, numbers padded to 384 bytes, x = PBKDF2-HMAC-SHA256(pin, salt || name, iter, 32).
    /// </summary>
    public static class Srp
    {
        public static readonly BigInteger N = E2e.ToBig(E2e.UnHex(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"));
        public static readonly BigInteger G = 5;
        public const int Iter = 210000;
        const int NBytes = 384;

        public static byte[] Pad(BigInteger n) => E2e.Fixed(n, NBytes);
        static byte[] H(params byte[][] parts) => E2e.Sha256(E2e.Concat(parts));
        static BigInteger Mod(BigInteger a) { var r = a % N; return r.Sign < 0 ? r + N : r; }

        public static BigInteger K => E2e.ToBig(H(Pad(N), Pad(G)));
        public static BigInteger X(string name, string pin, byte[] salt, int iter) =>
            E2e.ToBig(E2e.Pbkdf2(pin, E2e.Concat(salt, E2e.Utf8(name)), iter));

        public class Proof { public BigInteger A; public byte[] M1, Key; }

        /// <summary>Client side of one login; <paramref name="a"/> only for tests.</summary>
        public static Proof Make(string name, string pin, byte[] salt, int iter, BigInteger b, BigInteger? a = null)
        {
            if ((b % N).IsZero) throw new CryptographicException("The answer of the server is not valid");
            var av = a ?? E2e.ToBig(E2e.Random(32));
            var A = BigInteger.ModPow(G, av, N);
            var u = E2e.ToBig(H(Pad(A), Pad(b)));
            if (u.IsZero) throw new CryptographicException("The answer of the server is not valid");
            var x = X(name, pin, salt, iter);
            var s = BigInteger.ModPow(Mod(b - K * BigInteger.ModPow(G, x, N)), av + u * x, N);
            var key = H(Pad(s));
            return new Proof { A = A, M1 = H(Pad(A), Pad(b), key), Key = key };
        }

        public static bool CheckM2(Proof p, string m2) => E2e.Equal(E2e.UnB64(m2), H(Pad(p.A), p.M1, p.Key));

        /// <summary>Verifier for the PIN just typed (POST /api/auth/srp/register).</summary>
        public static System.Collections.Generic.Dictionary<string, object> Registration(string name, string pin)
        {
            var salt = E2e.Random(16);
            var v = BigInteger.ModPow(G, X(name, pin, salt, Iter), N);
            return new System.Collections.Generic.Dictionary<string, object> { ["salt"] = E2e.B64(salt), ["iter"] = Iter, ["v"] = E2e.B64(Pad(v)) };
        }

        public static string ToB64(BigInteger n) => E2e.B64(Pad(n));
        public static BigInteger FromB64(string s) => E2e.ToBig(E2e.UnB64(s));
    }
}
