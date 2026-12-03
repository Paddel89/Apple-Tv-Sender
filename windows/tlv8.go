package main

// HomeKit TLV8 encoding (values > 255 bytes are split into fragments of the same type).

const (
	tlvMethod     = 0
	tlvIdentifier = 1
	tlvSalt       = 2
	tlvPublicKey  = 3
	tlvProof      = 4
	tlvEncrypted  = 5
	tlvSeq        = 6
	tlvError      = 7
	tlvSignature  = 10
	tlvName       = 0x11
)

type tlvItem struct {
	t int
	v []byte
}

func tlvWrite(items ...tlvItem) []byte {
	var o []byte
	for _, it := range items {
		v := it.v
		p := 0
		for {
			n := len(v) - p
			if n > 255 {
				n = 255
			}
			o = append(o, byte(it.t), byte(n))
			o = append(o, v[p:p+n]...)
			p += n
			if p >= len(v) {
				break
			}
		}
	}
	return o
}

func tlvRead(d []byte) map[int][]byte {
	m := map[int][]byte{}
	p, last := 0, -1
	for p+2 <= len(d) {
		t, n := int(d[p]), int(d[p+1])
		end := p + 2 + n
		if end > len(d) {
			end = len(d)
		}
		v := append([]byte(nil), d[p+2:end]...)
		if old, ok := m[t]; ok && t == last {
			m[t] = append(old, v...)
		} else {
			m[t] = v
		}
		last = t
		p += 2 + n
	}
	return m
}

func b1(v int) []byte { return []byte{byte(v)} }
