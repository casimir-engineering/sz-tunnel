/* SPDX-License-Identifier: Apache-2.0
 *
 * Site routing for SZ Tunnel: chosen domain names (and their subdomains) connect directly instead of through
 * the tunnel, or, in the other mode, only chosen names use the tunnel.
 *
 * The tunnel only sees addresses, so names are followed through DNS. Every name lookup an app sends into the
 * tunnel passes through here first:
 *   - a name that connects directly is answered here, from Chinese public DNS servers reached outside the tunnel
 *     (AliDNS and DNSPod), and the IPv4 addresses in the answer are remembered as "direct". IPv6 answers are
 *     withheld for these names, so apps use IPv4, which every network carries.
 *   - any other lookup goes on through the tunnel unchanged; the addresses in its answer are remembered as
 *     "tunnel", which wins if a direct name shares one of them.
 * A new connection to a direct address is then taken off the tunnel: a small TCP/IP stack (gVisor) accepts it
 * and opens the same connection to the same address from a socket outside the tunnel (VpnService.protect).
 * Connections keep the way they started on, even when the address is later learnt the other way.
 *
 * Android tries encrypted DNS (port 853, and HTTPS on 443 for public resolvers) to the tunnel's DNS servers when
 * it can; those attempts are dropped so lookups stay readable here and Android falls back to plain DNS.
 */

package main

/*
#include <stdint.h>
extern int awgProtect(int fd);
*/
import "C"

import (
	"compress/gzip"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
	"golang.org/x/net/dns/dnsmessage"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

// Chinese public resolvers, reached outside the tunnel, for names that connect directly.
var directResolvers = []string{"223.5.5.5:53", "119.29.29.29:53", "223.6.6.6:53", "119.28.28.28:53"}

const (
	directMinTTL = 6 * time.Hour   // apps keep addresses longer than DNS says; so do we
	tunnelMinTTL = 30 * time.Minute
	tcpIdle      = 2 * time.Hour
	udpIdle      = 3 * time.Minute
	headroom     = 16 // bytes kept in front of written packets, as the WireGuard device does
)

type siteConfig struct {
	listedDirect bool // "except" mode: listed names connect directly; "only" mode: listed names use the tunnel
	names        map[string]struct{}
	china        *domainList
	guards       []netip.Addr // the tunnel's DNS servers: no encrypted DNS to them
}

var (
	siteMu   sync.Mutex
	siteConf *siteConfig
)

/*
awgSetSiteRouting takes effect at the next awgTurnOn. Empty turns site routing off. Lines:

	mode except|only
	china <path to a file with one domain per line (gzip if it ends in .gz)>
	site <domain>
	dns <address of one of the tunnel's DNS servers>
*/
//export awgSetSiteRouting
func awgSetSiteRouting(conf string) *C.char {
	c, err := parseSiteConfig(strings.Clone(conf)) // conf lives in Java's memory only during this call
	siteMu.Lock()
	siteConf = c
	siteMu.Unlock()
	if err != nil {
		return C.CString(err.Error())
	}
	return nil
}

func parseSiteConfig(conf string) (*siteConfig, error) {
	if strings.TrimSpace(conf) == "" {
		return nil, nil
	}
	c := &siteConfig{listedDirect: true, names: map[string]struct{}{}}
	var problem error
	for _, line := range strings.Split(conf, "\n") {
		key, value, _ := strings.Cut(strings.TrimSpace(line), " ")
		value = strings.TrimSpace(value)
		switch key {
		case "mode":
			c.listedDirect = value != "only"
		case "site":
			if n := normalizeName(value); n != "" {
				c.names[n] = struct{}{}
			}
		case "china":
			l, err := loadDomainList(value)
			if err != nil {
				problem = err
			} else {
				c.china = l
			}
		case "dns":
			if a, err := netip.ParseAddr(value); err == nil {
				c.guards = append(c.guards, a.Unmap())
			}
		}
	}
	return c, problem
}

func normalizeName(s string) string {
	s = strings.ToLower(strings.TrimSpace(s))
	s = strings.TrimPrefix(s, "*.")
	s = strings.TrimPrefix(s, ".")
	return strings.TrimSuffix(s, ".")
}

// listed: the name or one of its parent domains is in the list.
func (c *siteConfig) listed(name string) bool {
	for s := normalizeName(name); s != ""; {
		if _, ok := c.names[s]; ok {
			return true
		}
		if c.china != nil && c.china.has(s) {
			return true
		}
		i := strings.IndexByte(s, '.')
		if i < 0 {
			break
		}
		s = s[i+1:]
	}
	return false
}

func (c *siteConfig) direct(name string) bool {
	n := normalizeName(name)
	if n == "" || n == "localhost" || strings.HasSuffix(n, ".arpa") || strings.HasSuffix(n, ".local") {
		return false // reverse lookups and local names stay with the tunnel's DNS
	}
	return c.listed(n) == c.listedDirect
}

// domainList is a sorted list of domains, loaded once per file and shared by every tunnel start.
type domainList struct{ names []string }

func (l *domainList) has(s string) bool {
	i := sort.SearchStrings(l.names, s)
	return i < len(l.names) && l.names[i] == s
}

var (
	listMu    sync.Mutex
	listCache = map[string]*domainList{}
)

func loadDomainList(path string) (*domainList, error) {
	st, err := os.Stat(path)
	if err != nil {
		return nil, err
	}
	key := path + "|" + st.ModTime().String() + "|" + strconv.FormatInt(st.Size(), 10)
	listMu.Lock()
	defer listMu.Unlock()
	if l, ok := listCache[key]; ok {
		return l, nil
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var r io.Reader = f
	if strings.HasSuffix(path, ".gz") {
		z, err := gzip.NewReader(f)
		if err != nil {
			return nil, err
		}
		r = z
	}
	data, err := io.ReadAll(r)
	if err != nil {
		return nil, err
	}
	// One string for the whole file: the names are slices of it, which keeps the list small in memory.
	var names []string
	for _, line := range strings.Split(string(data), "\n") {
		if n := normalizeName(line); n != "" && !strings.HasPrefix(n, "#") {
			names = append(names, n)
		}
	}
	sort.Strings(names)
	l := &domainList{names: names}
	listCache = map[string]*domainList{key: l}
	return l, nil
}

// withSiteRouting wraps the tunnel device when site routing is on; otherwise returns it unchanged.
func withSiteRouting(dev tun.Device, mtu int, logger *device.Logger) tun.Device {
	siteMu.Lock()
	c := siteConf
	siteMu.Unlock()
	if c == nil {
		return dev
	}
	if mtu <= 0 {
		mtu = 1280
	}
	t := &siteTun{Device: dev, conf: c, logger: logger, addrs: map[netip.Addr]addrEntry{}, flows: map[flowKey]time.Time{}}
	r, err := newRelay(dev, mtu, logger)
	if err != nil {
		logger.Errorf("Site routing off: %v", err)
		return dev
	}
	t.relay = r
	logger.Verbosef("Site routing: %d sites listed (%s), China list: %v", len(c.names),
		map[bool]string{true: "connect directly", false: "use the tunnel"}[c.listedDirect], c.china != nil)
	return t
}

type addrEntry struct {
	direct bool
	until  time.Time
}

type siteTun struct {
	tun.Device
	conf   *siteConfig
	logger *device.Logger
	relay  *relay

	mu    sync.RWMutex
	addrs map[netip.Addr]addrEntry

	// Only touched by the single TUN reader goroutine.
	flows     map[flowKey]time.Time // connections that go around the tunnel, by last packet
	lastSweep time.Time
}

func (t *siteTun) Close() error {
	t.relay.close()
	return t.Device.Close()
}

func (t *siteTun) learn(a netip.Addr, ttl uint32, direct bool) {
	a = a.Unmap()
	min := tunnelMinTTL
	if direct {
		min = directMinTTL
	}
	d := time.Duration(ttl) * time.Second
	if d < min {
		d = min
	}
	now := time.Now()
	t.mu.Lock()
	defer t.mu.Unlock()
	if old, ok := t.addrs[a]; ok && direct && !old.direct && now.Before(old.until) {
		return // the tunnel wins on a shared address
	}
	t.addrs[a] = addrEntry{direct: direct, until: now.Add(d)}
}

func (t *siteTun) isDirect(a netip.Addr) bool {
	t.mu.RLock()
	e, ok := t.addrs[a]
	t.mu.RUnlock()
	return ok && e.direct && time.Now().Before(e.until)
}

// Read is only ever called from the single TUN reader goroutine.
func (t *siteTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	n, err := t.Device.Read(bufs, sizes, offset)
	for i := 0; i < n; i++ {
		if sizes[i] > 0 && t.takeOutbound(bufs[i][offset:offset+sizes[i]]) {
			sizes[i] = 0 // the device skips empty packets
		}
	}
	t.sweep()
	return n, err
}

// Write sees what comes back from the tunnel: answers from the tunnel's DNS teach which addresses use it.
func (t *siteTun) Write(bufs [][]byte, offset int) (int, error) {
	for _, b := range bufs {
		if len(b) > offset {
			t.inspectInbound(b[offset:])
		}
	}
	return t.Device.Write(bufs, offset)
}

type packetInfo struct {
	proto        uint8
	src, dst     netip.Addr
	sport, dport uint16
	payload      []byte // transport payload (UDP only)
	tcpFlags     uint8
}

func parsePacket(p []byte) (pi packetInfo, ok bool) {
	var l4 []byte
	switch p[0] >> 4 {
	case 4:
		if len(p) < 20 {
			return pi, false
		}
		ihl := int(p[0]&0x0f) * 4
		total := int(binary.BigEndian.Uint16(p[2:4]))
		frag := binary.BigEndian.Uint16(p[6:8])
		if ihl < 20 || total > len(p) || total < ihl || frag&0x3fff != 0 {
			return pi, false // fragments go on as they are
		}
		pi.proto = p[9]
		pi.src = netip.AddrFrom4([4]byte(p[12:16]))
		pi.dst = netip.AddrFrom4([4]byte(p[16:20]))
		l4 = p[ihl:total]
	case 6:
		if len(p) < 40 {
			return pi, false
		}
		total := 40 + int(binary.BigEndian.Uint16(p[4:6]))
		if total > len(p) {
			return pi, false
		}
		pi.proto = p[6] // extension headers are rare enough to leave alone
		pi.src = netip.AddrFrom16([16]byte(p[8:24]))
		pi.dst = netip.AddrFrom16([16]byte(p[24:40]))
		l4 = p[40:total]
	default:
		return pi, false
	}
	switch pi.proto {
	case protoTCP:
		if len(l4) < 20 {
			return pi, false
		}
		pi.tcpFlags = l4[13]
	case protoUDP:
		if len(l4) < 8 {
			return pi, false
		}
		pi.payload = l4[8:]
	default:
		return pi, false
	}
	pi.sport = binary.BigEndian.Uint16(l4[0:2])
	pi.dport = binary.BigEndian.Uint16(l4[2:4])
	return pi, true
}

func (t *siteTun) takeOutbound(p []byte) bool {
	pi, ok := parsePacket(p)
	if !ok {
		return false
	}
	if pi.proto == protoUDP && pi.dport == 53 {
		return t.handleQuery(pi)
	}
	if t.isGuard(pi) {
		return true
	}
	k := flowKey{proto: pi.proto, sport: pi.sport, dport: pi.dport}
	if !pi.dst.Is4() {
		return false // direct names get IPv4 answers only
	}
	copy(k.src[:], pi.src.AsSlice())
	copy(k.dst[:], pi.dst.AsSlice())
	now := time.Now()
	if _, ok := t.flows[k]; ok {
		t.flows[k] = now
		t.relay.inject(p)
		return true
	}
	if !t.isDirect(pi.dst) {
		return false
	}
	// A new connection: TCP only from its first packet, so a connection already going through the tunnel stays.
	if pi.proto == protoTCP && pi.tcpFlags&0x12 != 0x02 {
		return false
	}
	t.flows[k] = now
	t.relay.inject(p)
	return true
}

// isGuard: encrypted DNS to the tunnel's DNS servers, which would hide lookups from site routing.
func (t *siteTun) isGuard(pi packetInfo) bool {
	if pi.dport != 853 && pi.dport != 443 {
		return false
	}
	dst := pi.dst.Unmap()
	for _, g := range t.conf.guards {
		if g == dst {
			return pi.dport == 853 && pi.proto == protoTCP || pi.dport == 443 && isPublic(g)
		}
	}
	return false
}

func isPublic(a netip.Addr) bool {
	return !(a.IsPrivate() || a.IsLoopback() || a.IsLinkLocalUnicast() ||
		netip.MustParsePrefix("100.64.0.0/10").Contains(a))
}

func (t *siteTun) sweep() {
	now := time.Now()
	if now.Sub(t.lastSweep) < time.Minute {
		return
	}
	t.lastSweep = now
	for k, seen := range t.flows {
		idle := udpIdle
		if k.proto == protoTCP {
			idle = tcpIdle
		}
		if now.Sub(seen) > idle {
			delete(t.flows, k)
		}
	}
	t.mu.Lock()
	for a, e := range t.addrs {
		if now.After(e.until) {
			delete(t.addrs, a)
		}
	}
	t.mu.Unlock()
}

// handleQuery answers lookups of names that connect directly; true when it took the packet.
func (t *siteTun) handleQuery(pi packetInfo) bool {
	var parser dnsmessage.Parser
	h, err := parser.Start(pi.payload)
	if err != nil || h.Response {
		return false
	}
	q, err := parser.Question()
	if err != nil || !t.conf.direct(q.Name.String()) {
		return false
	}
	query := append([]byte(nil), pi.payload...)
	go t.answerDirect(pi, h, q, query)
	return true
}

func (t *siteTun) answerDirect(pi packetInfo, h dnsmessage.Header, q dnsmessage.Question, query []byte) {
	var answer []byte
	switch q.Type {
	case dnsmessage.TypeAAAA, dnsmessage.Type(65), dnsmessage.Type(64): // AAAA, HTTPS, SVCB
		// No IPv6 or address hints for direct names: the app falls back to the A answer.
		answer = emptyAnswer(h, q, dnsmessage.RCodeSuccess)
	default:
		resp, err := exchangeDirect(query)
		if err != nil {
			answer = emptyAnswer(h, q, dnsmessage.RCodeServerFailure)
		} else {
			answer = resp
			t.learnAnswers(resp, true)
		}
	}
	if max := t.relay.mtu - 48 - 8; len(answer) > max {
		answer = truncated(h, q) // the app asks again over TCP, which goes through the tunnel
	}
	pkt := udpPacket(pi.dst, pi.src, 53, pi.sport, answer)
	buf := make([]byte, headroom+len(pkt))
	copy(buf[headroom:], pkt)
	t.Device.Write([][]byte{buf}, headroom)
}

func (t *siteTun) inspectInbound(p []byte) {
	if len(p) < 28 {
		return
	}
	pi, ok := parsePacket(p)
	if !ok || pi.proto != protoUDP || pi.sport != 53 {
		return
	}
	t.learnAnswers(pi.payload, false)
}

func (t *siteTun) learnAnswers(msg []byte, direct bool) {
	var p dnsmessage.Parser
	h, err := p.Start(msg)
	if err != nil || !h.Response {
		return
	}
	if p.SkipAllQuestions() != nil {
		return
	}
	for {
		ah, err := p.AnswerHeader()
		if err != nil {
			return
		}
		switch ah.Type {
		case dnsmessage.TypeA:
			r, err := p.AResource()
			if err != nil {
				return
			}
			t.learn(netip.AddrFrom4(r.A), ah.TTL, direct)
		case dnsmessage.TypeAAAA:
			r, err := p.AAAAResource()
			if err != nil {
				return
			}
			t.learn(netip.AddrFrom16(r.AAAA), ah.TTL, direct)
		default:
			if p.SkipAnswer() != nil {
				return
			}
		}
	}
}

func emptyAnswer(h dnsmessage.Header, q dnsmessage.Question, rcode dnsmessage.RCode) []byte {
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{
		ID: h.ID, Response: true, OpCode: h.OpCode, RecursionDesired: h.RecursionDesired,
		RecursionAvailable: true, RCode: rcode,
	})
	b.StartQuestions()
	b.Question(q)
	out, _ := b.Finish()
	return out
}

func truncated(h dnsmessage.Header, q dnsmessage.Question) []byte {
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{
		ID: h.ID, Response: true, Truncated: true, RecursionDesired: h.RecursionDesired, RecursionAvailable: true,
	})
	b.StartQuestions()
	b.Question(q)
	out, _ := b.Finish()
	return out
}

// exchangeDirect asks the Chinese resolvers at once, outside the tunnel; the first good answer wins.
func exchangeDirect(query []byte) ([]byte, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	type result struct {
		msg []byte
		err error
	}
	results := make(chan result, len(directResolvers))
	for i, server := range directResolvers {
		go func(server string, delay time.Duration) {
			select { // the backups only when the first two are slow
			case <-time.After(delay):
			case <-ctx.Done():
				results <- result{err: ctx.Err()}
				return
			}
			c, err := protectedDialer.DialContext(ctx, "udp", server)
			if err != nil {
				results <- result{err: err}
				return
			}
			defer c.Close()
			deadline, _ := ctx.Deadline()
			c.SetDeadline(deadline)
			if _, err := c.Write(query); err != nil {
				results <- result{err: err}
				return
			}
			buf := make([]byte, 4096)
			for {
				n, err := c.Read(buf)
				if err != nil {
					results <- result{err: err}
					return
				}
				if n >= 12 && buf[0] == query[0] && buf[1] == query[1] {
					results <- result{msg: buf[:n]}
					return
				}
			}
		}(server, time.Duration(i/2)*time.Second)
	}
	var last error
	for range directResolvers {
		r := <-results
		if r.err == nil {
			return r.msg, nil
		}
		last = r.err
	}
	return nil, last
}

var protectedDialer = &net.Dialer{
	Timeout:   10 * time.Second,
	KeepAlive: 30 * time.Second,
	Control: func(network, address string, c syscall.RawConn) error {
		var ok bool
		if err := c.Control(func(fd uintptr) { ok = C.awgProtect(C.int(fd)) != 0 }); err != nil {
			return err
		}
		if !ok {
			return errors.New("could not keep the socket outside the tunnel")
		}
		return nil
	},
}

func udpPacket(src, dst netip.Addr, sport, dport uint16, payload []byte) []byte {
	ulen := 8 + len(payload)
	var p []byte
	var l4 []byte
	if src.Is4() {
		p = make([]byte, 20+ulen)
		p[0] = 0x45
		binary.BigEndian.PutUint16(p[2:4], uint16(len(p)))
		p[6] = 0x40 // don't fragment
		p[8] = 64
		p[9] = protoUDP
		copy(p[12:16], src.AsSlice())
		copy(p[16:20], dst.AsSlice())
		binary.BigEndian.PutUint16(p[10:12], ^onesSum(p[:20], 0))
		l4 = p[20:]
	} else {
		p = make([]byte, 40+ulen)
		p[0] = 0x60
		binary.BigEndian.PutUint16(p[4:6], uint16(ulen))
		p[6] = protoUDP
		p[7] = 64
		copy(p[8:24], src.AsSlice())
		copy(p[24:40], dst.AsSlice())
		l4 = p[40:]
	}
	binary.BigEndian.PutUint16(l4[0:2], sport)
	binary.BigEndian.PutUint16(l4[2:4], dport)
	binary.BigEndian.PutUint16(l4[4:6], uint16(ulen))
	copy(l4[8:], payload)
	// Checksum over the pseudo-header and the datagram.
	var sum uint32
	sum = sumBytes(src.AsSlice(), sum)
	sum = sumBytes(dst.AsSlice(), sum)
	sum += uint32(protoUDP) + uint32(ulen)
	cs := ^onesSum(l4, sum)
	if cs == 0 {
		cs = 0xffff
	}
	binary.BigEndian.PutUint16(l4[6:8], cs)
	return p
}

func sumBytes(b []byte, sum uint32) uint32 {
	for i := 0; i+1 < len(b); i += 2 {
		sum += uint32(b[i])<<8 | uint32(b[i+1])
	}
	if len(b)%2 == 1 {
		sum += uint32(b[len(b)-1]) << 8
	}
	return sum
}

func onesSum(b []byte, sum uint32) uint16 {
	sum = sumBytes(b, sum)
	for sum>>16 != 0 {
		sum = sum&0xffff + sum>>16
	}
	return uint16(sum)
}

// relay ends the connections that go around the tunnel and opens them again outside it.
type relay struct {
	stack  *stack.Stack
	ep     *channel.Endpoint
	dev    tun.Device
	mtu    int
	logger *device.Logger
	ctx    context.Context
	cancel context.CancelFunc
}

func newRelay(dev tun.Device, mtu int, logger *device.Logger) (*relay, error) {
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	ep := channel.New(1024, uint32(mtu), "")
	if err := s.CreateNIC(1, ep); err != nil {
		return nil, errors.New(err.String())
	}
	s.SetPromiscuousMode(1, true) // accept packets for any address
	s.SetSpoofing(1, true)        // and answer from it
	s.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: 1},
		{Destination: header.IPv6EmptySubnet, NIC: 1},
	})
	sack := tcpip.TCPSACKEnabled(true)
	s.SetTransportProtocolOption(tcp.ProtocolNumber, &sack)
	moderate := tcpip.TCPModerateReceiveBufferOption(true)
	s.SetTransportProtocolOption(tcp.ProtocolNumber, &moderate)

	ctx, cancel := context.WithCancel(context.Background())
	r := &relay{stack: s, ep: ep, dev: dev, mtu: mtu, logger: logger, ctx: ctx, cancel: cancel}
	tcpFwd := tcp.NewForwarder(s, 0, 2048, r.handleTCP)
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)
	udpFwd := udp.NewForwarder(s, r.handleUDP)
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)
	go r.writeBack()
	return r, nil
}

func (r *relay) close() {
	r.cancel()
	r.stack.Close()
}

func (r *relay) inject(p []byte) {
	pkb := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(append([]byte(nil), p...))})
	if p[0]>>4 == 4 {
		r.ep.InjectInbound(header.IPv4ProtocolNumber, pkb)
	} else {
		r.ep.InjectInbound(header.IPv6ProtocolNumber, pkb)
	}
	pkb.DecRef()
}

// writeBack hands the stack's packets (answers to the apps) to the tunnel interface.
func (r *relay) writeBack() {
	for {
		pkt := r.ep.ReadContext(r.ctx)
		if pkt == nil {
			return
		}
		view := pkt.ToView()
		buf := make([]byte, headroom+view.Size())
		view.Read(buf[headroom:])
		view.Release()
		pkt.DecRef()
		if _, err := r.dev.Write([][]byte{buf}, headroom); err != nil && errors.Is(err, os.ErrClosed) {
			return
		}
	}
}

func addrPort(a tcpip.Address, port uint16) string {
	ip, _ := netip.AddrFromSlice(a.AsSlice())
	return netip.AddrPortFrom(ip.Unmap(), port).String()
}

func (r *relay) handleTCP(req *tcp.ForwarderRequest) {
	id := req.ID()
	remote, err := protectedDialer.DialContext(r.ctx, "tcp", addrPort(id.LocalAddress, id.LocalPort))
	if err != nil {
		req.Complete(true) // the app sees the connection refused, as it would directly
		return
	}
	var wq waiter.Queue
	ep, terr := req.CreateEndpoint(&wq)
	if terr != nil {
		req.Complete(true)
		remote.Close()
		return
	}
	req.Complete(false)
	ep.SocketOptions().SetKeepAlive(true)
	local := gonet.NewTCPConn(&wq, ep)
	pipeTCP(local, remote.(*net.TCPConn))
}

func pipeTCP(local *gonet.TCPConn, remote *net.TCPConn) {
	done := make(chan struct{}, 2)
	go func() {
		io.Copy(remote, local)
		remote.CloseWrite()
		done <- struct{}{}
	}()
	go func() {
		io.Copy(local, remote)
		local.CloseWrite()
		done <- struct{}{}
	}()
	<-done
	<-done
	local.Close()
	remote.Close()
}

func (r *relay) handleUDP(req *udp.ForwarderRequest) {
	id := req.ID()
	var wq waiter.Queue
	ep, terr := req.CreateEndpoint(&wq)
	if terr != nil {
		return
	}
	local := gonet.NewUDPConn(r.stack, &wq, ep)
	dst := addrPort(id.LocalAddress, id.LocalPort)
	go func() {
		defer local.Close()
		remote, err := protectedDialer.DialContext(r.ctx, "udp", dst)
		if err != nil {
			return
		}
		defer remote.Close()
		done := make(chan struct{}, 2)
		copyIdle := func(dst, src net.Conn) {
			buf := make([]byte, 65535)
			for {
				src.SetReadDeadline(time.Now().Add(udpIdle))
				n, err := src.Read(buf)
				if err != nil {
					break
				}
				if _, err := dst.Write(buf[:n]); err != nil {
					break
				}
			}
			done <- struct{}{}
		}
		go copyIdle(remote, local)
		go copyIdle(local, remote)
		<-done // either side idle or closed ends both
	}()
}
