package main

import (
	"bufio"
	"net"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

// Runs against the fake Apple TV servers in ../test (pyatv based). Set FAKE_PY to a python with pyatv.
func startFake(t *testing.T, script, port string) (*exec.Cmd, *strings.Builder) {
	py := os.Getenv("FAKE_PY")
	if py == "" {
		t.Skip("FAKE_PY not set")
	}
	cmd := exec.Command(py, "../test/"+script, port)
	out, _ := cmd.StdoutPipe()
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	var sb strings.Builder
	go func() {
		s := bufio.NewScanner(out)
		for s.Scan() {
			sb.WriteString(s.Text() + "\n")
		}
	}()
	for i := 0; i < 150; i++ {
		if c, err := net.Dial("tcp", "127.0.0.1:"+port); err == nil {
			c.Close()
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	t.Cleanup(func() { cmd.Process.Kill() })
	return cmd, &sb
}

func logger(t *testing.T) func(string) { return func(s string) { t.Log(s) } }

func TestAirPlayAgainstFake(t *testing.T) {
	_, out := startFake(t, "fake_atv.py", "17000")
	c := NewAirPlayClient("127.0.0.1", 17000, logger(t))
	if err := c.Connect(); err != nil {
		t.Fatal(err)
	}
	if err := c.PairStart(); err != nil {
		t.Fatal(err)
	}
	cr, err := c.PairFinish("1234")
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	cr = ParseCredentials(cr.Serialize())
	c = NewAirPlayClient("127.0.0.1", 17000, logger(t))
	if err := c.Connect(); err != nil {
		t.Fatal(err)
	}
	if err := c.Verify(cr); err != nil {
		t.Fatal(err)
	}
	if err := c.PlayURL("http://127.0.0.1:7100/media-x.mp4", 30); err != nil {
		t.Fatal(err)
	}
	time.Sleep(800 * time.Millisecond)
	c.RequestInfo()
	time.Sleep(800 * time.Millisecond)
	st, _, pos, _ := c.State()
	if st != "playing" {
		t.Fatalf("state = %q", st)
	}
	if pos < 4.9 {
		t.Fatalf("pos = %v", pos)
	}
	if err := c.Seek(60); err != nil {
		t.Fatal(err)
	}
	if err := c.SetRate(0); err != nil {
		t.Fatal(err)
	}
	time.Sleep(600 * time.Millisecond)
	if st, _, _, _ := c.State(); st != "paused" {
		t.Fatalf("state after pause = %q", st)
	}
	c.Stop()
	time.Sleep(300 * time.Millisecond)
	o := out.String()
	for _, want := range []string{"insertPlayQueueItem", "Start-Position", "'type': 'seek'", "'type': 'stop'", "EVENT reply"} {
		if !strings.Contains(o, want) {
			t.Errorf("fake did not see %q\n%s", want, o)
		}
	}
}

func TestRemoteAgainstFake(t *testing.T) {
	_, out := startFake(t, "fake_companion.py", "17001")
	r := NewRemoteClient("127.0.0.1", 17001, logger(t))
	if err := r.Connect(); err != nil {
		t.Fatal(err)
	}
	if err := r.PairStart(); err != nil {
		t.Fatal(err)
	}
	cr, err := r.PairFinish("1111")
	if err != nil {
		t.Fatal(err)
	}
	r.Close()
	r = NewRemoteClient("127.0.0.1", 17001, logger(t))
	if err := r.Connect(); err != nil {
		t.Fatal(err)
	}
	if err := r.Verify(cr); err != nil {
		t.Fatal(err)
	}
	if err := r.Start("aabbccddeeff", cr); err != nil {
		t.Fatal(err)
	}
	if err := r.Press(btnSelect); err != nil {
		t.Fatal(err)
	}
	apps, err := r.Apps()
	if err != nil || len(apps) != 2 || apps[0].Name != "Netflix" {
		t.Fatalf("apps = %v %v", apps, err)
	}
	r.Close()
	time.Sleep(200 * time.Millisecond)
	if !strings.Contains(out.String(), "MSG _hidC {'_hBtS': 2, '_hidC': 6}") {
		t.Errorf("fake output:\n%s", out.String())
	}
}

func TestCodecs(t *testing.T) {
	v := D{{"a", 1}, {"b", "hällo"}, {"c", []any{int64(1), 2.5, true, []byte{1, 2}}}, {"d", D{{"x", int64(1) << 40}}}}
	m := asMap(bplistRead(bplistWrite(v)))
	if m["b"] != "hällo" || asMap(m["d"])["x"] != int64(1)<<40 {
		t.Fatalf("bplist roundtrip: %#v", m)
	}
	o, err := opackUnpack(opackPack(v))
	if err != nil || asMap(o)["b"] != "hällo" {
		t.Fatalf("opack roundtrip: %#v %v", o, err)
	}
	tl := tlvRead(tlvWrite(tlvItem{3, make([]byte, 600)}, tlvItem{6, b1(2)}))
	if len(tl[3]) != 600 || tl[6][0] != 2 {
		t.Fatal("tlv8")
	}
}
