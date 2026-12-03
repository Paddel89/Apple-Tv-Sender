package main

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"math"
	"reflect"
)

// Apple's OPACK serialization (used by the Companion protocol).

func opackPack(v any) []byte {
	var b bytes.Buffer
	opackWrite(&b, v)
	return b.Bytes()
}

func leBytes(v uint64, n int) []byte {
	o := make([]byte, n)
	for i := 0; i < n; i++ {
		o[i] = byte(v >> (8 * i))
	}
	return o
}

func opackWrite(b *bytes.Buffer, v any) {
	if kvs, ok := entries(v); ok {
		n := len(kvs)
		if n > 0xF {
			n = 0xF
		}
		b.WriteByte(0xE0 + byte(n))
		for _, kv := range kvs {
			opackWrite(b, kv.K)
			opackWrite(b, kv.V)
		}
		if len(kvs) >= 0xF {
			b.WriteByte(0x03)
		}
		return
	}
	if i, ok := toInt64(v); ok {
		switch {
		case i >= 0 && i < 0x28:
			b.WriteByte(byte(i) + 8)
		case i >= 0 && i <= 0xff:
			b.WriteByte(0x30)
			b.Write(leBytes(uint64(i), 1))
		case i >= 0 && i <= 0xffff:
			b.WriteByte(0x31)
			b.Write(leBytes(uint64(i), 2))
		case i >= 0 && i <= 0xffffffff:
			b.WriteByte(0x32)
			b.Write(leBytes(uint64(i), 4))
		default:
			b.WriteByte(0x33)
			b.Write(leBytes(uint64(i), 8))
		}
		return
	}
	switch x := v.(type) {
	case nil:
		b.WriteByte(0x04)
	case bool:
		if x {
			b.WriteByte(1)
		} else {
			b.WriteByte(2)
		}
	case float64:
		b.WriteByte(0x36)
		b.Write(leBytes(math.Float64bits(x), 8))
	case string:
		s := []byte(x)
		switch {
		case len(s) <= 0x20:
			b.WriteByte(0x40 + byte(len(s)))
		case len(s) <= 0xff:
			b.WriteByte(0x61)
			b.Write(leBytes(uint64(len(s)), 1))
		case len(s) <= 0xffff:
			b.WriteByte(0x62)
			b.Write(leBytes(uint64(len(s)), 2))
		default:
			b.WriteByte(0x64)
			b.Write(leBytes(uint64(len(s)), 4))
		}
		b.Write(s)
	case []byte:
		switch {
		case len(x) <= 0x20:
			b.WriteByte(0x70 + byte(len(x)))
		case len(x) <= 0xff:
			b.WriteByte(0x91)
			b.Write(leBytes(uint64(len(x)), 1))
		case len(x) <= 0xffff:
			b.WriteByte(0x92)
			b.Write(leBytes(uint64(len(x)), 2))
		default:
			b.WriteByte(0x93)
			b.Write(leBytes(uint64(len(x)), 4))
		}
		b.Write(x)
	case []any:
		n := len(x)
		if n > 0xF {
			n = 0xF
		}
		b.WriteByte(0xD0 + byte(n))
		for _, e := range x {
			opackWrite(b, e)
		}
		if len(x) >= 0xF {
			b.WriteByte(0x03)
		}
	default:
		panic(fmt.Sprintf("opack: unsupported type %T", v))
	}
}

type opackReader struct {
	d    []byte
	p    int
	objs []any
}

func opackUnpack(d []byte) (res any, err error) {
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("opack: %v", r)
		}
	}()
	r := &opackReader{d: d}
	return r.read(), nil
}

func (r *opackReader) le(n int) uint64 {
	var v uint64
	for i := 0; i < n; i++ {
		v |= uint64(r.d[r.p+i]) << (8 * i)
	}
	r.p += n
	return v
}

func (r *opackReader) take(n int) []byte {
	o := append([]byte(nil), r.d[r.p:r.p+n]...)
	r.p += n
	return o
}

func (r *opackReader) read() any {
	t := int(r.d[r.p])
	r.p++
	var v any
	add := true
	switch {
	case t == 0x01:
		v, add = true, false
	case t == 0x02:
		v, add = false, false
	case t == 0x04:
		v, add = nil, false
	case t == 0x05:
		v = r.take(16)
	case t == 0x06:
		v = int64(r.le(8))
	case t >= 0x08 && t <= 0x2F:
		v, add = int64(t-8), false
	case t == 0x35:
		v = float64(math.Float32frombits(uint32(r.le(4))))
	case t == 0x36:
		v = math.Float64frombits(r.le(8))
	case t&0xF0 == 0x30:
		v = int64(r.le(1 << (t & 0xF)))
	case t >= 0x40 && t <= 0x60:
		v = string(r.take(t - 0x40))
	case t > 0x60 && t <= 0x64:
		v = string(r.take(int(r.le(t & 0xF))))
	case t >= 0x70 && t <= 0x90:
		v = r.take(t - 0x70)
	case t >= 0x91 && t <= 0x94:
		v = r.take(int(r.le(1 << ((t & 0xF) - 1))))
	case t&0xF0 == 0xD0:
		n := t & 0xF
		l := []any{}
		if n == 0xF {
			for r.d[r.p] != 0x03 {
				l = append(l, r.read())
			}
			r.p++
		} else {
			for i := 0; i < n; i++ {
				l = append(l, r.read())
			}
		}
		v, add = l, false
	case t&0xF0 == 0xE0:
		n := t & 0xF
		m := map[string]any{}
		if n == 0xF {
			for r.d[r.p] != 0x03 {
				k := r.read()
				m[asString(k)] = r.read()
			}
			r.p++
		} else {
			for i := 0; i < n; i++ {
				k := r.read()
				m[asString(k)] = r.read()
			}
		}
		v, add = m, false
	case t >= 0xA0 && t <= 0xC0:
		v, add = r.objs[t-0xA0], false
	case t >= 0xC1 && t <= 0xC4:
		v, add = r.objs[int(r.le(t-0xC0))], false
	default:
		panic(fmt.Sprintf("type 0x%x", t))
	}
	if add && !r.contains(v) {
		r.objs = append(r.objs, v)
	}
	return v
}

func (r *opackReader) contains(v any) bool {
	for _, o := range r.objs {
		if reflect.DeepEqual(o, v) {
			return true
		}
	}
	return false
}

var _ = binary.LittleEndian
