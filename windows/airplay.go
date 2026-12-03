package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"math"
	"net"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Credentials is the long-term pairing data (stored after pairing once).
type Credentials struct {
	ATVLtpk, OurSeed, ATVId, ClientId []byte
}

func (c *Credentials) Serialize() string {
	return hex.EncodeToString(c.ATVLtpk) + ":" + hex.EncodeToString(c.OurSeed) + ":" +
		hex.EncodeToString(c.ATVId) + ":" + hex.EncodeToString(c.ClientId)
}

func ParseCredentials(s string) *Credentials {
	p := strings.Split(s, ":")
	if len(p) != 4 {
		return nil
	}
	var c Credentials
	var err error
	if c.ATVLtpk, err = hex.DecodeString(p[0]); err != nil {
		return nil
	}
	if c.OurSeed, err = hex.DecodeString(p[1]); err != nil {
		return nil
	}
	if c.ATVId, err = hex.DecodeString(p[2]); err != nil {
		return nil
	}
	if c.ClientId, err = hex.DecodeString(p[3]); err != nil {
		return nil
	}
	return &c
}

func newUUID() string {
	b := randBytes(16)
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	return strings.ToUpper(fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:]))
}

func randUint32() uint32 { var b [4]byte; rand.Read(b[:]); return binary.BigEndian.Uint32(b[:]) }

// ---------------- HAP framed encryption ----------------

type hapStream struct {
	raw            io.Reader
	w              io.Writer
	outKey, inKey  []byte
	outCtr, inCtr  uint64
	buf            []byte
	wmu            sync.Mutex
}

func (h *hapStream) Read(p []byte) (int, error) {
	for len(h.buf) == 0 {
		var lb [2]byte
		if _, err := io.ReadFull(h.raw, lb[:]); err != nil {
			return 0, err
		}
		n := int(lb[0]) | int(lb[1])<<8
		ct := make([]byte, n+16)
		if _, err := io.ReadFull(h.raw, ct); err != nil {
			return 0, err
		}
		pt := aeadDecrypt(h.inKey, counterNonceHAP(h.inCtr), lb[:], ct)
		h.inCtr++
		if pt == nil {
			return 0, errors.New("Entschlüsselung fehlgeschlagen")
		}
		h.buf = pt
	}
	n := copy(p, h.buf)
	h.buf = h.buf[n:]
	return n, nil
}

func (h *hapStream) Write(data []byte) error {
	h.wmu.Lock()
	defer h.wmu.Unlock()
	var o []byte
	for p := 0; p < len(data); p += 1024 {
		n := len(data) - p
		if n > 1024 {
			n = 1024
		}
		lb := []byte{byte(n), byte(n >> 8)}
		o = append(o, lb...)
		o = append(o, aeadEncrypt(h.outKey, counterNonceHAP(h.outCtr), lb, data[p:p+n])...)
		h.outCtr++
	}
	_, err := h.w.Write(o)
	return err
}

// ---------------- HTTP/RTSP-style messages ----------------

type Response struct {
	Code    int
	Status  string
	Headers map[string]string // lower-case keys
	Body    []byte
}

func (r *Response) String() string { return fmt.Sprintf("%d %s (%d B)", r.Code, r.Status, len(r.Body)) }

func readLine(r *bufio.Reader) (string, error) {
	s, err := r.ReadString('\n')
	if err != nil && (err != io.EOF || s == "") {
		if err == io.EOF {
			return "", errors.New("Verbindung vom Apple TV geschlossen")
		}
		return "", err
	}
	return strings.TrimRight(s, "\r\n"), nil
}

func readMessage(r *bufio.Reader) (first string, hdr map[string]string, body []byte, err error) {
	for first == "" {
		if first, err = readLine(r); err != nil {
			return
		}
	}
	hdr = map[string]string{}
	for {
		var l string
		if l, err = readLine(r); err != nil {
			return
		}
		if l == "" {
			break
		}
		if i := strings.IndexByte(l, ':'); i > 0 {
			hdr[strings.ToLower(strings.TrimSpace(l[:i]))] = strings.TrimSpace(l[i+1:])
		}
	}
	if cl, ok := hdr["content-length"]; ok {
		n, _ := strconv.Atoi(cl)
		body = make([]byte, n)
		_, err = io.ReadFull(r, body)
	}
	return
}

// ---------------- client ----------------

type AirPlayClient struct {
	host string
	port int
	log  func(string)

	conn     net.Conn
	rawR     *bufio.Reader
	hap      *hapStream
	encR     *bufio.Reader
	shared   []byte
	reqMu    sync.Mutex
	cseq     int
	dacpID   string
	activeRm string
	sessID   uint32
	sessUUID string
	lastNoisy map[string]string

	psSalt, psServerPub []byte

	rtspURI      string
	streamID     string
	cmdSessionID string
	itemUUID     string
	messageID    int

	stMu          sync.Mutex
	playbackState string
	playbackError string
	infoMsgID     int
	lastInfo      map[string]any
	posSec, durSec, rate float64
	posAt         time.Time

	closed  bool
	lost    bool
	timing  *net.UDPConn
	evConn  net.Conn
	timingN int
}

func NewAirPlayClient(host string, port int, log func(string)) *AirPlayClient {
	return &AirPlayClient{host: host, port: port, log: log,
		dacpID:       fmt.Sprintf("%016X", binary.BigEndian.Uint64(randBytes(8))),
		activeRm:     strconv.FormatUint(uint64(randUint32()), 10),
		sessID:       randUint32() & 0x7fffffff,
		sessUUID:     newUUID(),
		cmdSessionID: newUUID(),
		lastNoisy:    map[string]string{},
		posSec:       -1, durSec: -1}
}

func (c *AirPlayClient) Connect() error {
	conn, err := net.DialTimeout("tcp", net.JoinHostPort(c.host, strconv.Itoa(c.port)), 5*time.Second)
	if err != nil {
		return err
	}
	if tc, ok := conn.(*net.TCPConn); ok {
		tc.SetNoDelay(true)
	}
	c.conn = conn
	c.rawR = bufio.NewReader(conn)
	c.log(fmt.Sprintf("TCP verbunden mit %s:%d", c.host, c.port))
	return nil
}

func (c *AirPlayClient) LocalIP() string {
	if a, ok := c.conn.LocalAddr().(*net.TCPAddr); ok {
		return a.IP.String()
	}
	return ""
}

type hdrs = []KV

func (c *AirPlayClient) Request(method, uri, proto string, h hdrs, body []byte) (*Response, error) {
	c.reqMu.Lock()
	defer c.reqMu.Unlock()
	c.cseq++
	var sb strings.Builder
	fmt.Fprintf(&sb, "%s %s %s\r\n", method, uri, proto)
	all := hdrs{{"CSeq", strconv.Itoa(c.cseq)}, {"DACP-ID", c.dacpID}, {"Active-Remote", c.activeRm},
		{"Client-Instance", c.dacpID}, {"User-Agent", "AirPlay/550.10"}}
	all = append(all, h...)
	all = append(all, KV{"Content-Length", strconv.Itoa(len(body))})
	for _, kv := range all {
		fmt.Fprintf(&sb, "%s: %v\r\n", kv.K, kv.V)
	}
	sb.WriteString("\r\n")
	msg := append([]byte(sb.String()), body...)
	c.conn.SetDeadline(time.Now().Add(15 * time.Second))
	defer c.conn.SetDeadline(time.Time{})
	var rd *bufio.Reader
	if c.hap != nil {
		if err := c.hap.Write(msg); err != nil {
			return nil, err
		}
		rd = c.encR
	} else {
		if _, err := c.conn.Write(msg); err != nil {
			return nil, err
		}
		rd = c.rawR
	}
	first, hd, b, err := readMessage(rd)
	if err != nil {
		return nil, err
	}
	p := strings.SplitN(first, " ", 3)
	if len(p) < 2 {
		return nil, fmt.Errorf("Unerwartete Antwort: %s", first)
	}
	r := &Response{Headers: hd, Body: b}
	r.Code, _ = strconv.Atoi(strings.TrimSpace(p[1]))
	if len(p) > 2 {
		r.Status = p[2]
	}
	noisy := uri == "/feedback" || uri == "/playback-info" || uri == "/command"
	key := fmt.Sprint(r.Code)
	if !noisy || c.lastNoisy[uri] != key {
		c.log(fmt.Sprintf("~%s %s -> %s", method, uri, r))
	}
	if noisy {
		c.lastNoisy[uri] = key
	}
	return r, nil
}

var hkpHeaders = hdrs{{"Connection", "keep-alive"}, {"X-Apple-HKP", "3"}, {"Content-Type", "application/octet-stream"}}

func (c *AirPlayClient) tlvPost(path string, tlv []byte) (map[int][]byte, error) {
	r, err := c.Request("POST", path, "HTTP/1.1", hkpHeaders, tlv)
	if err != nil {
		return nil, err
	}
	if r.Code != 200 {
		return nil, fmt.Errorf("%s fehlgeschlagen: HTTP %d %s", path, r.Code, r.Status)
	}
	m := tlvRead(r.Body)
	if e, ok := m[tlvError]; ok && len(e) > 0 {
		return nil, fmt.Errorf("Apple TV meldet Fehler (%s)", hapErrorText(int(e[0])))
	}
	return m, nil
}

func hapErrorText(e int) string {
	switch e {
	case 2:
		return "falsche PIN / Authentifizierung"
	case 3:
		return "zu viele Versuche, bitte kurz warten"
	case 4:
		return "maximale Anzahl Kopplungen erreicht"
	case 6:
		return "nicht verfügbar"
	case 7:
		return "beschäftigt"
	}
	return "Code " + strconv.Itoa(e)
}

// PairStart asks the Apple TV to show a PIN on the TV screen.
func (c *AirPlayClient) PairStart() error {
	if r, err := c.Request("POST", "/pair-pin-start", "HTTP/1.1", hkpHeaders, nil); err != nil {
		return err
	} else if r.Code != 200 {
		c.log(fmt.Sprintf("Hinweis: /pair-pin-start antwortete %d", r.Code))
	}
	m, err := c.tlvPost("/pair-setup", tlvWrite(tlvItem{tlvMethod, b1(0)}, tlvItem{tlvSeq, b1(1)}))
	if err != nil {
		return err
	}
	c.psSalt, c.psServerPub = m[tlvSalt], m[tlvPublicKey]
	if c.psSalt == nil || c.psServerPub == nil {
		return errors.New("pair-setup M2 unvollständig")
	}
	c.log("PIN sollte jetzt auf dem Fernseher stehen")
	return nil
}

// PairFinish completes pairing with the PIN shown on the TV.
func (c *AirPlayClient) PairFinish(pin string) (*Credentials, error) {
	return pairFinishCommon(pin, c.psSalt, c.psServerPub, strings.ToLower(newUUID()), nil,
		func(m []byte) (map[int][]byte, error) { return c.tlvPost("/pair-setup", m) }, c.log)
}

// pairFinishCommon runs pair-setup M3..M6 (shared by AirPlay and Companion).
func pairFinishCommon(pin string, salt, serverPub []byte, pairingID string, extra []tlvItem,
	post func([]byte) (map[int][]byte, error), log func(string)) (*Credentials, error) {
	if salt == nil {
		return nil, errors.New("Kopplung nicht gestartet")
	}
	seed := randBytes(32)
	ltpk := edPublic(seed)
	pid := []byte(pairingID)
	srp := newSrpClient(salt, serverPub, strings.TrimSpace(pin), randBytes(32))
	m4, err := post(tlvWrite(tlvItem{tlvSeq, b1(3)}, tlvItem{tlvPublicKey, srp.A}, tlvItem{tlvProof, srp.M1}))
	if err != nil {
		return nil, err
	}
	if p := m4[tlvProof]; p == nil || !srp.verifyServer(p) {
		return nil, errors.New("PIN falsch?")
	}
	devX := hkdf32("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", srp.K)
	key := hkdf32("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", srp.K)
	sig := edSign(seed, concat(devX, pid, ltpk))
	items := []tlvItem{{tlvIdentifier, pid}, {tlvPublicKey, ltpk}, {tlvSignature, sig}}
	items = append(items, extra...)
	enc := aeadEncrypt(key, []byte("PS-Msg05"), nil, tlvWrite(items...))
	m6, err := post(tlvWrite(tlvItem{tlvSeq, b1(5)}, tlvItem{tlvEncrypted, enc}))
	if err != nil {
		return nil, err
	}
	dec := aeadDecrypt(key, []byte("PS-Msg06"), nil, m6[tlvEncrypted])
	if dec == nil {
		return nil, errors.New("Antwort der Kopplung nicht entschlüsselbar")
	}
	t := tlvRead(dec)
	cr := &Credentials{ATVId: t[tlvIdentifier], ATVLtpk: t[tlvPublicKey], OurSeed: seed, ClientId: pid}
	if cr.ATVId == nil || cr.ATVLtpk == nil {
		return nil, errors.New("Kopplung unvollständig")
	}
	return cr, nil
}

// pairVerifyCommon runs pair-verify and returns the shared secret.
func pairVerifyCommon(cr *Credentials, post func(seq int, m []byte) (map[int][]byte, error), log func(string)) ([]byte, error) {
	priv := randBytes(32)
	pub := x25519Base(priv)
	m2, err := post(1, tlvWrite(tlvItem{tlvSeq, b1(1)}, tlvItem{tlvPublicKey, pub}))
	if err != nil {
		return nil, err
	}
	atvPub := m2[tlvPublicKey]
	if atvPub == nil {
		return nil, errors.New("pair-verify M2 unvollständig")
	}
	shared, err := x25519(priv, atvPub)
	if err != nil {
		return nil, err
	}
	key := hkdf32("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared)
	dec := aeadDecrypt(key, []byte("PV-Msg02"), nil, m2[tlvEncrypted])
	if dec == nil {
		return nil, errors.New("Kopplung ungültig – bitte neu koppeln")
	}
	t := tlvRead(dec)
	id, sig := t[tlvIdentifier], t[tlvSignature]
	if id == nil || !bytes.Equal(id, cr.ATVId) {
		log("Warnung: Apple-TV-ID passt nicht zur Kopplung")
	} else if !edVerify(cr.ATVLtpk, concat(atvPub, id, pub), sig) {
		log("Warnung: Signatur des Apple TV ungültig")
	}
	mySig := edSign(cr.OurSeed, concat(pub, cr.ClientId, atvPub))
	enc := aeadEncrypt(key, []byte("PV-Msg03"), nil, tlvWrite(tlvItem{tlvIdentifier, cr.ClientId}, tlvItem{tlvSignature, mySig}))
	if _, err := post(3, tlvWrite(tlvItem{tlvSeq, b1(3)}, tlvItem{tlvEncrypted, enc})); err != nil {
		return nil, err
	}
	return shared, nil
}

func (c *AirPlayClient) Verify(cr *Credentials) error {
	shared, err := pairVerifyCommon(cr, func(_ int, m []byte) (map[int][]byte, error) { return c.tlvPost("/pair-verify", m) }, c.log)
	if err != nil {
		return err
	}
	c.shared = shared
	c.hap = &hapStream{raw: c.rawR, w: c.conn,
		outKey: hkdf32("Control-Salt", "Control-Write-Encryption-Key", shared),
		inKey:  hkdf32("Control-Salt", "Control-Read-Encryption-Key", shared)}
	c.encR = bufio.NewReader(c.hap)
	c.log("Verschlüsselte Verbindung aktiv")
	return nil
}

// ---------------- playback ----------------

var plistHdr = hdrs{{"Content-Type", "application/x-apple-binary-plist"}}

func cmTime(sec float64) D {
	return D{{"value", int64(math.Round(sec * 1000))}, {"timescale", 1000}, {"flags", 1}, {"epoch", 0}}
}

func cmSeconds(o any) float64 {
	if f, ok := o.(float64); ok {
		return f
	}
	if i, ok := toInt64(o); ok {
		return float64(i)
	}
	m := asMap(o)
	if m == nil {
		return -1
	}
	v, ok1 := toInt64(m["value"])
	ts, ok2 := toInt64(m["timescale"])
	if !ok1 || !ok2 || ts <= 0 {
		return -1
	}
	if fl, ok := toInt64(m["flags"]); ok && fl&1 == 0 {
		return -1
	}
	return float64(v) / float64(ts)
}

func (c *AirPlayClient) setupBase() error {
	if err := c.startTimingServer(); err != nil {
		return err
	}
	setup := D{{"deviceID", "AA:BB:CC:DD:EE:FF"}, {"sessionUUID", c.sessUUID},
		{"timingPort", c.timing.LocalAddr().(*net.UDPAddr).Port}, {"timingProtocol", "NTP"},
		{"isMultiSelectAirPlay", true}, {"groupContainsGroupLeader", false}, {"macAddress", "AA:BB:CC:DD:EE:FF"},
		{"model", "iPhone14,3"}, {"name", "ATV Sender"}, {"osBuildVersion", "20F66"}, {"osName", "iPhone OS"},
		{"osVersion", "16.5"}, {"senderSupportsRelay", false}, {"sourceVersion", "690.7.1"},
		{"statsCollectionEnabled", false}}
	c.rtspURI = fmt.Sprintf("rtsp://%s/%d", c.LocalIP(), c.sessID)
	r, err := c.Request("SETUP", c.rtspURI, "RTSP/1.0", plistHdr, bplistWrite(setup))
	if err != nil {
		return err
	}
	if r.Code != 200 {
		return fmt.Errorf("SETUP fehlgeschlagen: %d %s", r.Code, r.Status)
	}
	if m := asMap(bplistRead(r.Body)); m != nil {
		if ep, ok := toInt64(m["eventPort"]); ok && ep > 0 {
			go c.eventChannel(int(ep))
		}
	}
	if _, err := c.Request("POST", "/feedback", "RTSP/1.0", nil, nil); err != nil {
		return err
	}
	if _, err := c.Request("RECORD", c.rtspURI, "RTSP/1.0", nil, nil); err != nil {
		return err
	}
	go c.feedbackLoop()
	return nil
}

// PlayURL makes the Apple TV fetch and play url (tvOS 18+ play queue over a type-130 stream).
func (c *AirPlayClient) PlayURL(url string, startSec float64) error {
	if err := c.setupBase(); err != nil {
		return err
	}
	st := D{{"type", 130}, {"controlType", 1}, {"channelID", newUUID()}, {"clientUUID", newUUID()},
		{"clientTypeUUID", "A6B27562-B43A-4F2D-B75F-82391E250194"}}
	r, err := c.Request("SETUP", c.rtspURI, "RTSP/1.0", plistHdr, bplistWrite(D{{"streams", []any{st}}}))
	if err != nil {
		return err
	}
	var sid any
	if m := asMap(bplistRead(r.Body)); m != nil {
		if l, ok := m["streams"].([]any); ok && len(l) > 0 {
			sid = asMap(l[0])["streamID"]
		}
	}
	if r.Code != 200 || sid == nil {
		c.log("Kein Steuer-Stream – nehme alte /play-Methode")
		return c.playOld(url)
	}
	c.streamID = asString(sid)
	c.itemUUID = newUUID()
	item := D{{"uuid", c.itemUUID}, {"mediaType", "file"}, {"Content-Location", url}}
	if startSec > 0 {
		item = append(item, KV{"Start-Position", cmTime(startSec)})
	}
	if _, err := c.command(D{{"type", "insertPlayQueueItem"}, {"item", item}}); err != nil {
		return err
	}
	if _, err := c.command(D{{"type", "setProperty"}, {"property", "actionAtItemEnd"}, {"value", 1}}); err != nil {
		return err
	}
	if err := c.SetRate(1); err != nil {
		return err
	}
	c.log("Wiedergabe in Warteschlange gestellt")
	return nil
}

func (c *AirPlayClient) command(data D) (*Response, error) {
	h := append(hdrs{}, plistHdr...)
	h = append(h, KV{"X-Apple-ProtocolVersion", "1"}, KV{"X-Apple-Session-ID", c.cmdSessionID}, KV{"X-Apple-StreamID", c.streamID})
	r, err := c.Request("POST", "/command", "HTTP/1.1", h, bplistWrite(D{{"params", D{{"data", bplistWrite(data)}}}}))
	if err != nil {
		return nil, err
	}
	if r.Code >= 400 {
		return r, fmt.Errorf("Befehl %v abgelehnt: %d", data[0].V, r.Code)
	}
	return r, nil
}

func (c *AirPlayClient) playOld(url string) error {
	play := D{{"Content-Location", url}, {"Start-Position-Seconds", 0.0}, {"uuid", strings.ToLower(newUUID())},
		{"streamType", 1}, {"mediaType", "file"}, {"volume", 1.0}, {"rate", 1.0}, {"model", "iPhone14,3"}}
	h := append(hdrs{}, plistHdr...)
	h = append(h, KV{"X-Apple-ProtocolVersion", "1"}, KV{"X-Apple-Stream-ID", "1"}, KV{"X-Apple-Session-ID", strings.ToLower(c.sessUUID)})
	r, err := c.Request("POST", "/play", "HTTP/1.1", h, bplistWrite(play))
	if err != nil {
		return err
	}
	if r.Code >= 400 {
		return fmt.Errorf("/play abgelehnt: %d %s", r.Code, r.Status)
	}
	_, err = c.Request("POST", "/rate?value=1.000000", "RTSP/1.0", nil, nil)
	return err
}

func (c *AirPlayClient) SetRate(rate float64) error {
	if c.streamID != "" {
		_, err := c.command(D{{"type", "setRate"}, {"rate", rate}})
		return err
	}
	_, err := c.Request("POST", fmt.Sprintf("/rate?value=%.6f", rate), "RTSP/1.0", nil, nil)
	return err
}

func (c *AirPlayClient) Seek(sec float64) error {
	if c.streamID == "" {
		_, err := c.Request("POST", fmt.Sprintf("/scrub?position=%.3f", sec), "HTTP/1.1", nil, nil)
		return err
	}
	_, err := c.command(D{{"type", "seek"}, {"time", cmTime(sec)}, {"item", D{{"uuid", c.itemUUID}}}})
	return err
}

func (c *AirPlayClient) StopPlayback() error {
	if c.streamID != "" {
		_, err := c.command(D{{"type", "stop"}})
		return err
	}
	_, err := c.Request("POST", "/stop", "HTTP/1.1", nil, nil)
	return err
}

// RequestInfo asks for playback info; the answer arrives on the event channel.
func (c *AirPlayClient) RequestInfo() {
	if c.streamID == "" {
		return
	}
	c.messageID++
	c.stMu.Lock()
	c.infoMsgID = c.messageID
	c.stMu.Unlock()
	c.command(D{{"type", "playbackInfo"}, {"kind", "request"}, {"messageID", c.messageID}})
}

func (c *AirPlayClient) State() (state, errText string, pos, dur float64) {
	c.stMu.Lock()
	defer c.stMu.Unlock()
	pos = c.posSec
	if pos >= 0 && c.playbackState == "playing" {
		pos += c.rate * time.Since(c.posAt).Seconds()
	}
	if c.durSec > 0 && pos > c.durSec {
		pos = c.durSec
	}
	return c.playbackState, c.playbackError, pos, c.durSec
}

func (c *AirPlayClient) IsLost() bool { c.stMu.Lock(); defer c.stMu.Unlock(); return c.closed || c.lost }

func (c *AirPlayClient) setPosLocked(cm any) {
	if v := cmSeconds(cm); v >= 0 {
		c.posSec, c.posAt = v, time.Now()
	}
}

func (c *AirPlayClient) absorbLocked(m map[string]any) {
	if v, ok := m["position"]; ok {
		c.setPosLocked(v)
	}
	if d := cmSeconds(m["duration"]); d > 0 {
		c.durSec = d
	}
	if r, ok := m["rate"].(float64); ok {
		c.rate = r
	} else if r, ok := toInt64(m["rate"]); ok {
		c.rate = float64(r)
	}
}

func (c *AirPlayClient) handleEvent(msg any) {
	m := asMap(msg)
	if m == nil {
		return
	}
	data, _ := asMap(m["params"])["data"].([]byte)
	if data == nil {
		c.log("~Apple TV Meldung: " + asString(m["type"]))
		return
	}
	e := asMap(bplistRead(data))
	if e == nil {
		return
	}
	c.stMu.Lock()
	defer c.stMu.Unlock()
	if asString(e["kind"]) == "response" {
		if id, ok := toInt64(e["messageID"]); ok && int(id) == c.infoMsgID {
			info := asMap(e["info"])
			if info == nil {
				info = map[string]any{}
			}
			c.lastInfo = info
			c.absorbLocked(info)
		}
		return
	}
	switch asString(e["type"]) {
	case "error":
		c.playbackError = asString(e["error"])
		c.log("Apple TV Fehler: " + c.playbackError)
	case "playbackState":
		if c.posSec >= 0 && c.playbackState == "playing" {
			c.posSec += c.rate * time.Since(c.posAt).Seconds()
			c.posAt = time.Now()
		}
		c.absorbLocked(e)
		c.playbackState = asString(e["name"])
		c.log("~Apple TV Zustand: " + c.playbackState)
	default:
		if asString(e["name"]) == "timeJumped" {
			c.setPosLocked(e["position"])
		}
	}
}

func (c *AirPlayClient) feedbackLoop() {
	for {
		time.Sleep(2 * time.Second)
		c.stMu.Lock()
		closed := c.closed
		c.stMu.Unlock()
		if closed {
			return
		}
		if _, err := c.Request("POST", "/feedback", "RTSP/1.0", nil, nil); err != nil {
			c.stMu.Lock()
			if !c.closed {
				c.lost = true
				c.log("Verbindung zum Apple TV unterbrochen: " + err.Error())
			}
			c.stMu.Unlock()
			return
		}
	}
}

func ntpNow() uint64 {
	now := time.Now()
	sec := uint64(now.Unix()) + 0x83AA7E80
	frac := (uint64(now.Nanosecond()) << 32) / 1e9
	return sec<<32 | frac
}

func (c *AirPlayClient) startTimingServer() error {
	u, err := net.ListenUDP("udp4", &net.UDPAddr{Port: 0})
	if err != nil {
		return err
	}
	c.timing = u
	go func() {
		buf := make([]byte, 128)
		for {
			n, addr, err := u.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if n < 32 {
				continue
			}
			if c.timingN < 1 {
				c.log("~Zeit-Sync-Anfrage vom Apple TV erhalten")
			}
			c.timingN++
			o := make([]byte, 32)
			o[0], o[1], o[3] = buf[0], 0xd3, 7
			copy(o[8:16], buf[24:32])
			binary.BigEndian.PutUint64(o[16:], ntpNow())
			copy(o[24:32], o[16:24])
			u.WriteToUDP(o, addr)
		}
	}()
	return nil
}

func (c *AirPlayClient) eventChannel(port int) {
	var conn net.Conn
	for i := 0; i < 5 && conn == nil; i++ {
		cc, err := net.DialTimeout("tcp", net.JoinHostPort(c.host, strconv.Itoa(port)), 3*time.Second)
		if err != nil {
			time.Sleep(time.Second)
			continue
		}
		conn = cc
	}
	if conn == nil {
		c.log("Event-Kanal: keine Verbindung")
		return
	}
	c.stMu.Lock()
	c.evConn = conn
	c.stMu.Unlock()
	c.log("~Event-Kanal verbunden")
	es := &hapStream{raw: conn, w: conn,
		outKey: hkdf32("Events-Salt", "Events-Read-Encryption-Key", c.shared),
		inKey:  hkdf32("Events-Salt", "Events-Write-Encryption-Key", c.shared)}
	rd := bufio.NewReader(es)
	for {
		first, h, body, err := readMessage(rd)
		if err != nil {
			return
		}
		if len(body) > 0 {
			c.handleEvent(bplistRead(body))
		}
		proto := first[strings.LastIndexByte(first, ' ')+1:]
		resp := proto + " 200 OK\r\nContent-Length: 0\r\nAudio-Latency: 0\r\n"
		if v, ok := h["cseq"]; ok {
			resp += "CSeq: " + v + "\r\n"
		}
		if v, ok := h["server"]; ok {
			resp += "Server: " + v + "\r\n"
		}
		es.Write([]byte(resp + "\r\n"))
	}
}

func (c *AirPlayClient) Stop() {
	c.stMu.Lock()
	closed := c.closed
	c.stMu.Unlock()
	if closed {
		return
	}
	if c.hap != nil {
		c.StopPlayback()
	}
	c.Close()
}

func (c *AirPlayClient) Close() {
	c.stMu.Lock()
	c.closed = true
	ev := c.evConn
	c.stMu.Unlock()
	if c.conn != nil {
		c.conn.Close()
	}
	if ev != nil {
		ev.Close()
	}
	if c.timing != nil {
		c.timing.Close()
	}
}
