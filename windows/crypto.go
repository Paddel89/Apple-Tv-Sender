package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha512"
	"encoding/binary"
	"io"
	"math/big"

	"golang.org/x/crypto/chacha20poly1305"
	"golang.org/x/crypto/curve25519"
	"golang.org/x/crypto/hkdf"
)

func randBytes(n int) []byte {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return b
}

func concat(parts ...[]byte) []byte {
	var o []byte
	for _, p := range parts {
		o = append(o, p...)
	}
	return o
}

func sha512Sum(parts ...[]byte) []byte {
	h := sha512.New()
	for _, p := range parts {
		h.Write(p)
	}
	return h.Sum(nil)
}

// hkdf32 is HKDF-SHA512 with a 32-byte output, as used by HAP.
func hkdf32(salt, info string, ikm []byte) []byte {
	r := hkdf.New(sha512.New, ikm, []byte(salt), []byte(info))
	out := make([]byte, 32)
	if _, err := io.ReadFull(r, out); err != nil {
		panic(err)
	}
	return out
}

func pad12(n []byte) []byte {
	if len(n) == 12 {
		return n
	}
	o := make([]byte, 12)
	copy(o[12-len(n):], n)
	return o
}

// aeadEncrypt returns ciphertext||tag. Short nonces are left-padded with zeros (HAP style).
func aeadEncrypt(key, nonce, aad, plain []byte) []byte {
	a, err := chacha20poly1305.New(key)
	if err != nil {
		panic(err)
	}
	return a.Seal(nil, pad12(nonce), plain, aad)
}

// aeadDecrypt returns nil if authentication fails.
func aeadDecrypt(key, nonce, aad, ct []byte) []byte {
	a, err := chacha20poly1305.New(key)
	if err != nil {
		return nil
	}
	p, err := a.Open(nil, pad12(nonce), ct, aad)
	if err != nil {
		return nil
	}
	if p == nil {
		p = []byte{}
	}
	return p
}

// counterNonceHAP: 4 zero bytes then 64-bit little-endian counter (AirPlay HAP framing).
func counterNonceHAP(c uint64) []byte {
	n := make([]byte, 12)
	binary.LittleEndian.PutUint64(n[4:], c)
	return n
}

// counterNonceCompanion: 64-bit little-endian counter then 4 zero bytes.
func counterNonceCompanion(c uint64) []byte {
	n := make([]byte, 12)
	binary.LittleEndian.PutUint64(n[:8], c)
	return n
}

func edPublic(seed []byte) []byte {
	return []byte(ed25519.NewKeyFromSeed(seed).Public().(ed25519.PublicKey))
}

func edSign(seed, msg []byte) []byte { return ed25519.Sign(ed25519.NewKeyFromSeed(seed), msg) }

func edVerify(pub, msg, sig []byte) bool {
	if len(pub) != ed25519.PublicKeySize || len(sig) != ed25519.SignatureSize {
		return false
	}
	return ed25519.Verify(pub, msg, sig)
}

func x25519Base(priv []byte) []byte {
	p, err := curve25519.X25519(priv, curve25519.Basepoint)
	if err != nil {
		panic(err)
	}
	return p
}

func x25519(priv, pub []byte) ([]byte, error) { return curve25519.X25519(priv, pub) }

// ---------------- SRP-6a, 3072-bit, SHA-512 (HAP, user "Pair-Setup") ----------------

var srpN, _ = new(big.Int).SetString(
	"FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD"+
		"EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"+
		"EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"+
		"83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"+
		"E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510"+
		"15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"+
		"ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C"+
		"BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16)
var srpG = big.NewInt(5)

func padN(v *big.Int) []byte {
	b := v.Bytes()
	n := len(srpN.Bytes())
	if len(b) >= n {
		return b
	}
	o := make([]byte, n)
	copy(o[n-len(b):], b)
	return o
}

func hInt(parts ...[]byte) *big.Int { return new(big.Int).SetBytes(sha512Sum(parts...)) }

type srpClient struct {
	A, M1, K   []byte
	expectedM2 []byte
}

func newSrpClient(salt, serverB []byte, pin string, aBytes []byte) *srpClient {
	a := new(big.Int).SetBytes(aBytes)
	B := new(big.Int).SetBytes(serverB)
	k := hInt(srpN.Bytes(), padN(srpG))
	bigA := new(big.Int).Exp(srpG, a, srpN)
	u := hInt(padN(bigA), padN(B))
	inner := sha512Sum([]byte("Pair-Setup:" + pin))
	x := hInt(salt, inner)
	v := new(big.Int).Exp(srpG, x, srpN)
	base := new(big.Int).Sub(B, new(big.Int).Mul(k, v))
	base.Mod(base, srpN)
	exp := new(big.Int).Add(a, new(big.Int).Mul(u, x))
	S := new(big.Int).Exp(base, exp, srpN)
	c := &srpClient{}
	c.K = sha512Sum(S.Bytes())
	hx := new(big.Int).Xor(hInt(srpN.Bytes()), hInt(srpG.Bytes()))
	hu := sha512Sum([]byte("Pair-Setup"))
	c.A = bigA.Bytes()
	c.M1 = sha512Sum(hx.Bytes(), hu, salt, c.A, B.Bytes(), c.K)
	c.expectedM2 = sha512Sum(c.A, c.M1, c.K)
	return c
}

func (c *srpClient) verifyServer(m2 []byte) bool { return bytes.Equal(m2, c.expectedM2) }
