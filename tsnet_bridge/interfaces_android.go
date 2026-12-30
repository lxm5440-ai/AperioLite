//go:build android

package tsnet_bridge

import (
	"encoding/json"
	"net"
	"strings"
	"sync"

	"tailscale.com/net/netmon"
)

type javaInterfaceSnapshot struct {
	Index           int      `json:"index"`
	MTU             int      `json:"mtu"`
	Name            string   `json:"name"`
	HardwareAddr    string   `json:"hardwareAddr"`
	Up              bool     `json:"up"`
	Loopback        bool     `json:"loopback"`
	PointToPoint    bool     `json:"pointToPoint"`
	Multicast       bool     `json:"multicast"`
	Addrs           []string `json:"addrs"`
}

var (
	ifaceMu        sync.RWMutex
	cachedIfaces   []netmon.Interface
)

func init() {
	// Android 11+ SELinux denies untrusted_app access to NETLINK_ROUTE sockets,
	// so Go's net.Interfaces() fails with "route ip+net: netlinkrib: permission denied".
	// Register an Android-safe getter backed by java.net.NetworkInterface snapshots
	// supplied from Kotlin via SetInterfaces (with a minimal loopback fallback).
	netmon.RegisterInterfaceGetter(androidSafeInterfaces)
}

// SetInterfaces stores a JSON array of network interfaces collected via Android's
// permitted java.net.NetworkInterface API. Safe to call before Start and on network changes.
func SetInterfaces(rawJSON string) {
	var items []javaInterfaceSnapshot
	if err := json.Unmarshal([]byte(rawJSON), &items); err != nil {
		return
	}
	out := make([]netmon.Interface, 0, len(items))
	for _, item := range items {
		name := strings.TrimSpace(item.Name)
		if name == "" {
			continue
		}
		var flags net.Flags
		if item.Up {
			flags |= net.FlagUp
		}
		if item.Loopback {
			flags |= net.FlagLoopback
		}
		if item.PointToPoint {
			flags |= net.FlagPointToPoint
		}
		if item.Multicast {
			flags |= net.FlagMulticast
		}
		var hw net.HardwareAddr
		if item.HardwareAddr != "" {
			if parsed, err := net.ParseMAC(item.HardwareAddr); err == nil {
				hw = parsed
			}
		}
		addrs := make([]net.Addr, 0, len(item.Addrs))
		for _, rawAddr := range item.Addrs {
			rawAddr = strings.TrimSpace(rawAddr)
			if rawAddr == "" {
				continue
			}
			// Strip IPv6 zone suffix (e.g. fe80::1%wlan0/64 -> fe80::1/64).
			if pct := strings.IndexByte(rawAddr, '%'); pct != -1 {
				if slash := strings.IndexByte(rawAddr, '/'); slash != -1 && slash > pct {
					rawAddr = rawAddr[:pct] + rawAddr[slash:]
				} else {
					rawAddr = rawAddr[:pct]
				}
			}
			if _, ipNet, err := net.ParseCIDR(rawAddr); err == nil && ipNet != nil {
				addrs = append(addrs, ipNet)
				continue
			}
			if ip := net.ParseIP(rawAddr); ip != nil {
				bits := 32
				if ip.To4() == nil {
					bits = 128
				}
				addrs = append(addrs, &net.IPNet{IP: ip, Mask: net.CIDRMask(bits, bits)})
			}
		}
		ni := &net.Interface{
			Index:        item.Index,
			MTU:          item.MTU,
			Name:         name,
			HardwareAddr: hw,
			Flags:        flags,
		}
		out = append(out, netmon.Interface{
			Interface: ni,
			AltAddrs:  addrs,
		})
	}
	if len(out) == 0 {
		return
	}
	ifaceMu.Lock()
	cachedIfaces = out
	ifaceMu.Unlock()
}

func androidSafeInterfaces() ([]netmon.Interface, error) {
	ifaceMu.RLock()
	snap := cachedIfaces
	ifaceMu.RUnlock()
	if len(snap) > 0 {
		cp := make([]netmon.Interface, len(snap))
		copy(cp, snap)
		return cp, nil
	}
	// Never call net.Interfaces() on Android here: it opens NETLINK_ROUTE and fails.
	// Provide a minimal loopback interface until Kotlin supplies the live Java snapshot.
	return []netmon.Interface{
		{
			Interface: &net.Interface{
				Index: 1,
				MTU:   65536,
				Name:  "lo",
				Flags: net.FlagUp | net.FlagLoopback,
			},
			AltAddrs: []net.Addr{
				&net.IPNet{
					IP:   net.IPv4(127, 0, 0, 1),
					Mask: net.CIDRMask(8, 32),
				},
			},
		},
	}, nil
}
