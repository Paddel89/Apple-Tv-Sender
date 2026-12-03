package main

import (
	"fmt"
	"sort"
)

// D is an ordered dictionary used when building plists / OPACK messages.
type D []KV

// KV is one entry of D.
type KV struct {
	K string
	V any
}

// entries returns the dictionary entries of a D or map[string]any in a stable order.
func entries(v any) ([]KV, bool) {
	switch m := v.(type) {
	case D:
		return m, true
	case map[string]any:
		keys := make([]string, 0, len(m))
		for k := range m {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		out := make([]KV, 0, len(m))
		for _, k := range keys {
			out = append(out, KV{k, m[k]})
		}
		return out, true
	}
	return nil, false
}

func toInt64(v any) (int64, bool) {
	switch n := v.(type) {
	case int:
		return int64(n), true
	case int64:
		return n, true
	case int32:
		return int64(n), true
	case uint64:
		return int64(n), true
	case uint32:
		return int64(n), true
	}
	return 0, false
}

func asMap(v any) map[string]any { m, _ := v.(map[string]any); return m }

func asString(v any) string {
	if v == nil {
		return ""
	}
	if s, ok := v.(string); ok {
		return s
	}
	return fmt.Sprint(v)
}
