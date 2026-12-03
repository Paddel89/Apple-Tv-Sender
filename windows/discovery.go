package main

import (
	"net"
	"strings"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

// Minimal Bonjour (mDNS) browser using legacy unicast queries: the query is sent from an
// ephemeral port, so responders answer directly to us (no need to bind port 5353).

type Device struct {
	ID            string `json:"id"`
	Name          string `json:"name"`
	Model         string `json:"model"`
	IP            string `json:"ip"`
	Port          int    `json:"port"`
	CompanionPort int    `json:"companionPort"`
}

type svcInfo struct {
	instance string
	target   string
	port     int
	txt      map[string]string
	ips      []string
}

func discover(timeout time.Duration) []Device {
	types := []string{"_airplay._tcp.local.", "_companion-link._tcp.local."}
	q := buildQuery(types)
	var conns []*net.UDPConn
	for _, ip := range localIPv4s() {
		c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: ip, Port: 0})
		if err == nil {
			conns = append(conns, c)
		}
	}
	if len(conns) == 0 {
		if c, err := net.ListenUDP("udp4", &net.UDPAddr{Port: 0}); err == nil {
			conns = append(conns, c)
		}
	}
	dst := &net.UDPAddr{IP: net.IPv4(224, 0, 0, 251), Port: 5353}
	results := make(chan []byte, 256)
	deadline := time.Now().Add(timeout)
	for _, c := range conns {
		c.SetReadDeadline(deadline)
		go func(c *net.UDPConn) {
			buf := make([]byte, 9000)
			for {
				n, _, err := c.ReadFromUDP(buf)
				if err != nil {
					return
				}
				results <- append([]byte(nil), buf[:n]...)
			}
		}(c)
	}
	send := func() {
		for _, c := range conns {
			c.WriteToUDP(q, dst)
		}
	}
	send()
	resend := time.NewTicker(time.Second)
	defer resend.Stop()
	defer func() {
		for _, c := range conns {
			c.Close()
		}
	}()

	ptr := map[string][]string{}     // type -> instances
	srv := map[string]*svcInfo{}     // instance -> info
	addrs := map[string][]string{}   // hostname -> ips
	get := func(inst string) *svcInfo {
		if srv[inst] == nil {
			srv[inst] = &svcInfo{instance: inst, txt: map[string]string{}}
		}
		return srv[inst]
	}
	timer := time.NewTimer(time.Until(deadline))
	defer timer.Stop()
loop:
	for {
		select {
		case <-timer.C:
			break loop
		case <-resend.C:
			send()
		case pkt := <-results:
			var p dnsmessage.Parser
			if _, err := p.Start(pkt); err != nil {
				continue
			}
			p.SkipAllQuestions()
			var recs []dnsmessage.Resource
			for _, sect := range []func() ([]dnsmessage.Resource, error){p.AllAnswers, p.AllAuthorities, p.AllAdditionals} {
				rs, err := sect()
				if err != nil {
					break
				}
				recs = append(recs, rs...)
			}
			for _, r := range recs {
				name := strings.ToLower(r.Header.Name.String())
				switch b := r.Body.(type) {
				case *dnsmessage.PTRResource:
					inst := b.PTR.String()
					if !contains(ptr[name], inst) {
						ptr[name] = append(ptr[name], inst)
					}
				case *dnsmessage.SRVResource:
					s := get(r.Header.Name.String())
					s.target, s.port = strings.ToLower(b.Target.String()), int(b.Port)
				case *dnsmessage.TXTResource:
					s := get(r.Header.Name.String())
					for _, t := range b.TXT {
						if i := strings.IndexByte(t, '='); i > 0 {
							s.txt[strings.ToLower(t[:i])] = t[i+1:]
						}
					}
				case *dnsmessage.AResource:
					ip := net.IP(b.A[:]).String()
					if !contains(addrs[name], ip) {
						addrs[name] = append(addrs[name], ip)
					}
				}
			}
		}
	}

	compPorts := map[string]int{} // ip -> companion port
	for _, inst := range ptr[types[1]] {
		if s := srv[inst]; s != nil && s.port > 0 {
			for _, ip := range addrs[s.target] {
				compPorts[ip] = s.port
			}
		}
	}
	var out []Device
	seen := map[string]bool{}
	for _, inst := range ptr[types[0]] {
		s := srv[inst]
		if s == nil || len(addrs[s.target]) == 0 {
			continue
		}
		d := Device{Name: instanceName(inst, types[0]), Model: s.txt["model"], IP: addrs[s.target][0], Port: s.port}
		d.ID = strings.ToUpper(s.txt["deviceid"])
		if d.ID == "" {
			d.ID = strings.ToUpper(s.txt["pi"])
		}
		if d.ID == "" {
			d.ID = d.IP
		}
		if d.Port == 0 {
			d.Port = 7000
		}
		d.CompanionPort = compPorts[d.IP]
		if d.Model != "" && !strings.HasPrefix(d.Model, "AppleTV") {
			continue // speakers, smart TVs etc.
		}
		if !seen[d.ID] {
			seen[d.ID] = true
			out = append(out, d)
		}
	}
	return out
}

func instanceName(inst, typ string) string {
	n := strings.TrimSuffix(inst, "."+typ)
	n = strings.TrimSuffix(n, typ)
	n = strings.ReplaceAll(n, `\ `, " ")
	if i := strings.IndexByte(n, '@'); i >= 0 && i < len(n)-1 {
		n = n[i+1:]
	}
	return decodeDNSEscapes(n)
}

// decodeDNSEscapes turns \DDD sequences (UTF-8 bytes) back into text.
func decodeDNSEscapes(s string) string {
	var b []byte
	for i := 0; i < len(s); i++ {
		if s[i] == '\\' && i+3 < len(s) && isDigits(s[i+1:i+4]) {
			v := (int(s[i+1]-'0')*100 + int(s[i+2]-'0')*10 + int(s[i+3]-'0'))
			b = append(b, byte(v))
			i += 3
			continue
		}
		if s[i] == '\\' && i+1 < len(s) {
			i++
		}
		b = append(b, s[i])
	}
	return string(b)
}

func isDigits(s string) bool {
	if len(s) != 3 {
		return false
	}
	for i := 0; i < 3; i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

func contains(l []string, s string) bool {
	for _, x := range l {
		if x == s {
			return true
		}
	}
	return false
}

func buildQuery(types []string) []byte {
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{})
	b.EnableCompression()
	b.StartQuestions()
	for _, t := range types {
		b.Question(dnsmessage.Question{Name: dnsmessage.MustNewName(t), Type: dnsmessage.TypePTR, Class: dnsmessage.ClassINET})
	}
	out, _ := b.Finish()
	return out
}

func localIPv4s() []net.IP {
	var out []net.IP
	ifs, _ := net.Interfaces()
	for _, i := range ifs {
		if i.Flags&net.FlagUp == 0 || i.Flags&net.FlagLoopback != 0 || i.Flags&net.FlagMulticast == 0 {
			continue
		}
		as, _ := i.Addrs()
		for _, a := range as {
			if n, ok := a.(*net.IPNet); ok && n.IP.To4() != nil {
				out = append(out, n.IP.To4())
			}
		}
	}
	return out
}
