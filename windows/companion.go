package main

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Apple TV remote control over the Companion protocol: own HAP pairing,
// then HID button presses and app launching.

const (
	btnUp = 1; btnDown = 2; btnLeft = 3; btnRight = 4; btnMenu = 5; btnSelect = 6; btnHome = 7
	btnVolUp = 8; btnVolDown = 9; btnSleep = 12; btnWake = 13; btnPlayPause = 14
)

const (
	frPSStart = 3; frPSNext = 4; frPVStart = 5; frPVNext = 6; frUOpack = 7; frEOpack = 8; frPOpack = 9
)

type RemoteClient struct {
	host string
	port int
	log  func(string)

	conn           net.Conn
	wmu            sync.Mutex
	outKey, inKey  []byte
	outCtr, inCtr  uint64
	authQ          chan map[string]any
	wmuWait        sync.Mutex
	waiting        map[int64]chan map[string]any
	xid            int64
	closed         bool
	psSalt, psPub  []byte
}

func NewRemoteClient(host string, port int, log func(string)) *RemoteClient {
	return &RemoteClient{host: host, port: port, log: log, authQ: make(chan map[string]any, 4),
		waiting: map[int64]chan map[string]any{}, xid: 1000 + int64(randUint32()%30000)}
}

func (r *RemoteClient) Connect() error {
	c, err := net.DialTimeout("tcp", net.JoinHostPort(r.host, strconv.Itoa(r.port)), 5*time.Second)
	if err != nil {
		return err
	}
	r.conn = c
	go r.readLoop()
	r.log(fmt.Sprintf("~Fernbedienung: verbunden mit %s:%d", r.host, r.port))
	return nil
}

func (r *RemoteClient) IsClosed() bool { r.wmuWait.Lock(); defer r.wmuWait.Unlock(); return r.closed }

func (r *RemoteClient) Close() {
	r.wmuWait.Lock()
	r.closed = true
	r.wmuWait.Unlock()
	if r.conn != nil {
		r.conn.Close()
	}
}

func (r *RemoteClient) send(t int, payload []byte) error {
	r.wmu.Lock()
	defer r.wmu.Unlock()
	enc := r.outKey != nil && len(payload) > 0
	l := len(payload)
	if enc {
		l += 16
	}
	hdr := []byte{byte(t), byte(l >> 16), byte(l >> 8), byte(l)}
	if enc {
		payload = aeadEncrypt(r.outKey, counterNonceCompanion(r.outCtr), hdr, payload)
		r.outCtr++
	}
	_, err := r.conn.Write(concat(hdr, payload))
	return err
}

func (r *RemoteClient) readLoop() {
	defer func() {
		r.wmuWait.Lock()
		wasClosed := r.closed
		r.closed = true
		r.wmuWait.Unlock()
		if !wasClosed {
			r.log("Fernbedienung: Verbindung getrennt")
		}
	}()
	hdr := make([]byte, 4)
	for {
		if _, err := io.ReadFull(r.conn, hdr); err != nil {
			return
		}
		l := int(hdr[1])<<16 | int(hdr[2])<<8 | int(hdr[3])
		p := make([]byte, l)
		if _, err := io.ReadFull(r.conn, p); err != nil {
			return
		}
		if r.inKey != nil && l > 0 {
			p = aeadDecrypt(r.inKey, counterNonceCompanion(r.inCtr), hdr, p)
			r.inCtr++
			if p == nil {
				r.log("Fernbedienung: Entschlüsselung fehlgeschlagen")
				return
			}
		}
		t := int(hdr[0])
		if l == 0 {
			continue
		}
		o, err := opackUnpack(p)
		if err != nil {
			continue
		}
		m := asMap(o)
		if m == nil {
			continue
		}
		if t >= frPSStart && t <= frPVNext {
			select {
			case r.authQ <- m:
			default:
			}
			continue
		}
		if t != frEOpack && t != frUOpack && t != frPOpack {
			continue
		}
		if tt, _ := toInt64(m["_t"]); tt == 3 {
			x, _ := toInt64(m["_x"])
			r.wmuWait.Lock()
			q := r.waiting[x]
			delete(r.waiting, x)
			r.wmuWait.Unlock()
			if q != nil {
				q <- m
			}
		}
	}
}

func (r *RemoteClient) auth(t int, msg D) (map[int][]byte, error) {
	for len(r.authQ) > 0 {
		<-r.authQ
	}
	if err := r.send(t, opackPack(msg)); err != nil {
		return nil, err
	}
	timeout := 8 * time.Second
	if t == frPSNext {
		timeout = 30 * time.Second
	}
	var m map[string]any
	select {
	case m = <-r.authQ:
	case <-time.After(timeout):
		return nil, errors.New("Apple TV antwortet nicht (Kopplung)")
	}
	pd, ok := m["_pd"].([]byte)
	if !ok {
		return nil, errors.New("Kopplungsdaten fehlen")
	}
	tlv := tlvRead(pd)
	if e, ok := tlv[tlvError]; ok && len(e) > 0 {
		return nil, fmt.Errorf("Apple TV meldet Fehler (%s)", hapErrorText(int(e[0])))
	}
	return tlv, nil
}

func (r *RemoteClient) PairStart() error {
	m, err := r.auth(frPSStart, D{{"_pd", tlvWrite(tlvItem{tlvMethod, b1(0)}, tlvItem{tlvSeq, b1(1)})}, {"_pwTy", 1}})
	if err != nil {
		return err
	}
	r.psSalt, r.psPub = m[tlvSalt], m[tlvPublicKey]
	if r.psSalt == nil || r.psPub == nil {
		return errors.New("Kopplung: Antwort unvollständig")
	}
	r.log("Fernbedienung: PIN sollte jetzt auf dem Fernseher stehen")
	return nil
}

func (r *RemoteClient) PairFinish(pin string) (*Credentials, error) {
	info := opackPack(D{{"name", "ATV Sender (Windows)"}, {"model", "Windows"}})
	cr, err := pairFinishCommon(pin, r.psSalt, r.psPub, newUUID(), []tlvItem{{tlvName, info}},
		func(m []byte) (map[int][]byte, error) { return r.auth(frPSNext, D{{"_pd", m}, {"_pwTy", 1}}) }, r.log)
	if err == nil {
		r.log("Fernbedienung gekoppelt ✓")
	}
	return cr, err
}

func (r *RemoteClient) Verify(cr *Credentials) error {
	shared, err := pairVerifyCommon(cr, func(seq int, m []byte) (map[int][]byte, error) {
		if seq == 1 {
			return r.auth(frPVStart, D{{"_pd", m}, {"_auTy", 4}})
		}
		return r.auth(frPVNext, D{{"_pd", m}})
	}, r.log)
	if err != nil {
		return err
	}
	r.outKey = hkdf32("", "ClientEncrypt-main", shared)
	r.inKey = hkdf32("", "ServerEncrypt-main", shared)
	return nil
}

func (r *RemoteClient) Request(id string, content D) (map[string]any, error) {
	q := make(chan map[string]any, 1)
	r.wmuWait.Lock()
	x := r.xid
	r.xid++
	r.waiting[x] = q
	r.wmuWait.Unlock()
	defer func() { r.wmuWait.Lock(); delete(r.waiting, x); r.wmuWait.Unlock() }()
	if content == nil {
		content = D{}
	}
	if err := r.send(frEOpack, opackPack(D{{"_i", id}, {"_t", 2}, {"_c", content}, {"_x", x}})); err != nil {
		return nil, err
	}
	select {
	case m := <-q:
		if em, ok := m["_em"]; ok {
			r.log(fmt.Sprintf("Fernbedienung: %s → %v", id, em))
		}
		return m, nil
	case <-time.After(5 * time.Second):
		return nil, nil
	}
}

// Start opens the remote session after Verify.
func (r *RemoteClient) Start(deviceIDHex string, cr *Credentials) error {
	r.Request("_systemInfo", D{{"_bf", 0}, {"_cf", 512}, {"_clFl", 128}, {"_i", deviceIDHex}, {"_idsID", string(cr.ClientId)},
		{"_pubID", deviceIDHex}, {"_sf", 256}, {"_sv", "170.18"}, {"model", "iPhone10,6"}, {"name", "ATV Sender"}})
	r.Request("_touchStart", D{{"_height", 1000.0}, {"_tFl", 0}, {"_width", 1000.0}})
	resp, err := r.Request("_sessionStart", D{{"_srvT", "com.apple.tvremoteservices"}, {"_sid", int64(randUint32())}})
	if err != nil {
		return err
	}
	if resp == nil {
		return errors.New("Apple TV startet keine Fernbedienungs-Sitzung")
	}
	r.Request("TVRCSessionStart", D{{"ProtocolVersionKey", "1.2"}})
	r.log("Fernbedienung bereit ✓")
	return nil
}

func (r *RemoteClient) Press(button int) error {
	if _, err := r.Request("_hidC", D{{"_hBtS", 1}, {"_hidC", button}}); err != nil {
		return err
	}
	_, err := r.Request("_hidC", D{{"_hBtS", 2}, {"_hidC", button}})
	return err
}

func (r *RemoteClient) Hold(button int, d time.Duration) error {
	if _, err := r.Request("_hidC", D{{"_hBtS", 1}, {"_hidC", button}}); err != nil {
		return err
	}
	time.Sleep(d)
	_, err := r.Request("_hidC", D{{"_hBtS", 2}, {"_hidC", button}})
	return err
}

func (r *RemoteClient) LaunchApp(bundleID string) error {
	_, err := r.Request("_launchApp", D{{"_bundleID", bundleID}})
	return err
}

type TVApp struct {
	Name string `json:"name"`
	ID   string `json:"id"`
}

func (r *RemoteClient) Apps() ([]TVApp, error) {
	resp, err := r.Request("FetchLaunchableApplicationsEvent", nil)
	if err != nil {
		return nil, err
	}
	var out []TVApp
	for id, name := range asMap(resp["_c"]) {
		out = append(out, TVApp{Name: asString(name), ID: id})
	}
	sort.Slice(out, func(i, j int) bool { return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name) })
	return out, nil
}

var _ = binary.LittleEndian
