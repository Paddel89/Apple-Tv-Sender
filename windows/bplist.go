package main

import (
	"encoding/binary"
	"fmt"
	"math"
	"unicode/utf16"
)

// Minimal Apple binary property list writer/reader.

type bpNode struct {
	raw  []byte // encoded scalar (nil for containers)
	kind byte   // 'd' dict, 'a' array, 's' scalar
	refs []int  // dict: keys then values; array: values
}

func bplistWrite(root any) []byte {
	var nodes []bpNode
	var add func(v any) int
	add = func(v any) int {
		if kvs, ok := entries(v); ok {
			idx := len(nodes)
			nodes = append(nodes, bpNode{kind: 'd'})
			var keys, vals []int
			for _, kv := range kvs {
				keys = append(keys, add(kv.K))
			}
			for _, kv := range kvs {
				vals = append(vals, add(kv.V))
			}
			nodes[idx].refs = append(keys, vals...)
			return idx
		}
		if l, ok := v.([]any); ok {
			idx := len(nodes)
			nodes = append(nodes, bpNode{kind: 'a'})
			var refs []int
			for _, x := range l {
				refs = append(refs, add(x))
			}
			nodes[idx].refs = refs
			return idx
		}
		nodes = append(nodes, bpNode{kind: 's', raw: bpScalar(v)})
		return len(nodes) - 1
	}
	add(root)
	n := len(nodes)
	refSize := 1
	if n >= 256 {
		refSize = 2
	}
	out := []byte("bplist00")
	offsets := make([]int, n)
	for i, nd := range nodes {
		offsets[i] = len(out)
		switch nd.kind {
		case 'd':
			out = bpMarker(out, 0xD0, len(nd.refs)/2)
			out = bpRefs(out, nd.refs, refSize)
		case 'a':
			out = bpMarker(out, 0xA0, len(nd.refs))
			out = bpRefs(out, nd.refs, refSize)
		default:
			out = append(out, nd.raw...)
		}
	}
	tableOff := len(out)
	offSize := 1
	if tableOff >= 65536 {
		offSize = 4
	} else if tableOff >= 256 {
		offSize = 2
	}
	for _, off := range offsets {
		for s := (offSize - 1) * 8; s >= 0; s -= 8 {
			out = append(out, byte(off>>s))
		}
	}
	tr := make([]byte, 32)
	tr[6], tr[7] = byte(offSize), byte(refSize)
	binary.BigEndian.PutUint64(tr[8:], uint64(n))
	binary.BigEndian.PutUint64(tr[16:], 0)
	binary.BigEndian.PutUint64(tr[24:], uint64(tableOff))
	return append(out, tr...)
}

func bpRefs(out []byte, refs []int, size int) []byte {
	for _, r := range refs {
		if size == 2 {
			out = append(out, byte(r>>8))
		}
		out = append(out, byte(r))
	}
	return out
}

func bpMarker(out []byte, t byte, l int) []byte {
	if l < 15 {
		return append(out, t|byte(l))
	}
	out = append(out, t|0xF)
	switch {
	case l < 256:
		return append(out, 0x10, byte(l))
	case l < 65536:
		return append(out, 0x11, byte(l>>8), byte(l))
	default:
		return append(out, 0x12, byte(l>>24), byte(l>>16), byte(l>>8), byte(l))
	}
}

func bpScalar(v any) []byte {
	if i, ok := toInt64(v); ok {
		switch {
		case i >= 0 && i < 256:
			return []byte{0x10, byte(i)}
		case i >= 0 && i < 65536:
			return []byte{0x11, byte(i >> 8), byte(i)}
		case i >= 0 && i <= 0xffffffff:
			return []byte{0x12, byte(i >> 24), byte(i >> 16), byte(i >> 8), byte(i)}
		default:
			b := make([]byte, 9)
			b[0] = 0x13
			binary.BigEndian.PutUint64(b[1:], uint64(i))
			return b
		}
	}
	switch x := v.(type) {
	case bool:
		if x {
			return []byte{0x09}
		}
		return []byte{0x08}
	case float64:
		b := make([]byte, 9)
		b[0] = 0x23
		binary.BigEndian.PutUint64(b[1:], math.Float64bits(x))
		return b
	case string:
		ascii := true
		for _, r := range x {
			if r > 127 {
				ascii = false
				break
			}
		}
		if ascii {
			return append(bpMarker(nil, 0x50, len(x)), x...)
		}
		u := utf16.Encode([]rune(x))
		o := bpMarker(nil, 0x60, len(u))
		for _, c := range u {
			o = append(o, byte(c>>8), byte(c))
		}
		return o
	case []byte:
		return append(bpMarker(nil, 0x40, len(x)), x...)
	case nil:
		return []byte{0x00}
	}
	panic(fmt.Sprintf("bplist: unsupported type %T", v))
}

func bpNum(d []byte, o, n int) uint64 {
	var v uint64
	for i := 0; i < n; i++ {
		v = v<<8 | uint64(d[o+i])
	}
	return v
}

// bplistRead returns nil if d is not a valid binary plist.
func bplistRead(d []byte) (res any) {
	defer func() {
		if recover() != nil {
			res = nil
		}
	}()
	if len(d) < 40 || string(d[:6]) != "bplist" {
		return nil
	}
	t := len(d) - 32
	offSize, refSize := int(d[t+6]), int(d[t+7])
	num, top := int(bpNum(d, t+8, 8)), int(bpNum(d, t+16, 8))
	tableOff := int(bpNum(d, t+24, 8))
	offs := make([]int, num)
	for i := range offs {
		offs[i] = int(bpNum(d, tableOff+i*offSize, offSize))
	}
	return bpObj(d, offs, top, refSize, 0)
}

func bpObj(d []byte, offs []int, i, rs, depth int) any {
	if depth > 32 {
		return nil
	}
	o := offs[i]
	m := d[o]
	hi, lo := m>>4, int(m&0xf)
	switch hi {
	case 0:
		if lo == 9 {
			return true
		}
		if lo == 8 {
			return false
		}
		return nil
	case 1:
		return int64(bpNum(d, o+1, 1<<lo))
	case 2:
		n := 1 << lo
		bits := bpNum(d, o+1, n)
		if n == 4 {
			return float64(math.Float32frombits(uint32(bits)))
		}
		return math.Float64frombits(bits)
	case 3:
		return math.Float64frombits(bpNum(d, o+1, 8))
	}
	l, p := lo, o+1
	if lo == 0xf {
		n := 1 << (d[p] & 0xf)
		l = int(bpNum(d, p+1, n))
		p += 1 + n
	}
	switch hi {
	case 4:
		return append([]byte(nil), d[p:p+l]...)
	case 5:
		return string(d[p : p+l])
	case 6:
		u := make([]uint16, l)
		for k := range u {
			u[k] = uint16(d[p+2*k])<<8 | uint16(d[p+2*k+1])
		}
		return string(utf16.Decode(u))
	case 8:
		return int64(bpNum(d, p, l+1))
	case 0xA:
		out := make([]any, 0, l)
		for k := 0; k < l; k++ {
			out = append(out, bpObj(d, offs, int(bpNum(d, p+k*rs, rs)), rs, depth+1))
		}
		return out
	case 0xD:
		out := map[string]any{}
		for k := 0; k < l; k++ {
			key := bpObj(d, offs, int(bpNum(d, p+k*rs, rs)), rs, depth+1)
			val := bpObj(d, offs, int(bpNum(d, p+(l+k)*rs, rs)), rs, depth+1)
			out[asString(key)] = val
		}
		return out
	}
	return nil
}
