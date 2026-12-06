/* SPDX-License-Identifier: Apache-2.0
 *
 * Per-app internet blocking for SZ Tunnel.
 *
 * Apps chosen for blocking are routed into the tunnel by the Java side. Here, every packet they send is
 * dropped before it is encrypted: the owner of each new connection is looked up once through Android's
 * ConnectivityManager.getConnectionOwnerUid (a call back into Java) and the answer is cached per flow.
 * Nothing here runs unless at least one app is blocked.
 */

package main

/*
#include <stdint.h>
extern int awgOwnerUid(int proto, const uint8_t *src, int srcLen, int sport, const uint8_t *dst, int dstLen, int dport);
*/
import "C"

import (
	"sync"
	"time"
	"unsafe"

	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
)

var (
	blockedMu   sync.Mutex
	blockedUids map[int32]struct{}
)

//export awgSetBlockedUids
func awgSetBlockedUids(uids *C.int, n C.int) {
	m := make(map[int32]struct{}, int(n))
	if n > 0 && uids != nil {
		for _, u := range unsafe.Slice((*int32)(unsafe.Pointer(uids)), int(n)) {
			m[u] = struct{}{}
		}
	}
	blockedMu.Lock()
	blockedUids = m
	blockedMu.Unlock()
}

// withAppBlocking wraps the tunnel device when some apps are blocked; otherwise returns it unchanged.
func withAppBlocking(dev tun.Device) tun.Device {
	blockedMu.Lock()
	blocked := blockedUids
	blockedMu.Unlock()
	if len(blocked) == 0 {
		return dev
	}
	return &blockingTun{Device: dev, blocked: blocked, flows: make(map[flowKey]flowVerdict)}
}

type flowKey struct {
	proto        uint8
	src, dst     [16]byte
	sport, dport uint16
}

type flowVerdict struct {
	drop  bool
	until time.Time
}

type blockingTun struct {
	tun.Device
	blocked   map[int32]struct{}
	flows     map[flowKey]flowVerdict
	lastSweep time.Time
}

// Read is only ever called from the single TUN reader goroutine, so the flow cache needs no lock.
func (t *blockingTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	n, err := t.Device.Read(bufs, sizes, offset)
	for i := 0; i < n; i++ {
		if sizes[i] > 0 && t.shouldDrop(bufs[i][offset:offset+sizes[i]]) {
			sizes[i] = 0 // the device skips empty packets
		}
	}
	return n, err
}

const (
	protoTCP = 6
	protoUDP = 17
)

func (t *blockingTun) shouldDrop(p []byte) bool {
	var k flowKey
	var addrLen int
	switch p[0] >> 4 {
	case 4:
		if len(p) < 20 {
			return false
		}
		ihl := int(p[0]&0x0f) * 4
		fragOffset := (uint16(p[6])&0x1f)<<8 | uint16(p[7])
		if fragOffset != 0 || len(p) < ihl+4 {
			return false // later fragments carry no ports; the first one was already judged
		}
		k.proto = p[9]
		copy(k.src[:], p[12:16])
		copy(k.dst[:], p[16:20])
		k.sport = uint16(p[ihl])<<8 | uint16(p[ihl+1])
		k.dport = uint16(p[ihl+2])<<8 | uint16(p[ihl+3])
		addrLen = 4
	case 6:
		if len(p) < 44 {
			return false
		}
		k.proto = p[6]
		copy(k.src[:], p[8:24])
		copy(k.dst[:], p[24:40])
		k.sport = uint16(p[40])<<8 | uint16(p[41])
		k.dport = uint16(p[42])<<8 | uint16(p[43])
		addrLen = 16
	default:
		return false
	}
	if k.proto != protoTCP && k.proto != protoUDP {
		return false
	}

	now := time.Now()
	if v, ok := t.flows[k]; ok && now.Before(v.until) {
		return v.drop
	}

	uid := int32(C.awgOwnerUid(C.int(k.proto),
		(*C.uint8_t)(unsafe.Pointer(&k.src[0])), C.int(addrLen), C.int(k.sport),
		(*C.uint8_t)(unsafe.Pointer(&k.dst[0])), C.int(addrLen), C.int(k.dport)))
	_, drop := t.blocked[uid]
	ttl := 2 * time.Minute
	if uid < 0 {
		ttl = 3 * time.Second // owner not known yet: ask again soon
	}
	t.flows[k] = flowVerdict{drop: drop, until: now.Add(ttl)}

	if len(t.flows) > 4096 || now.Sub(t.lastSweep) > time.Minute {
		for key, v := range t.flows {
			if now.After(v.until) {
				delete(t.flows, key)
			}
		}
		t.lastSweep = now
	}
	return drop
}
