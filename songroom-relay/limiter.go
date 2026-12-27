package main

import (
	"net"
	"sync"
	"time"
)

// Limiter gives each address a burst of requests, refilled as time passes.
type Limiter struct {
	burst, perSecond float64

	mu    sync.Mutex
	known map[string]*allowance
}

type allowance struct {
	left float64
	at   time.Time
}

const maxKnown = 20_000

func NewLimiter(burst, perSecond float64) *Limiter {
	return &Limiter{burst: burst, perSecond: perSecond, known: map[string]*allowance{}}
}

func (l *Limiter) Allow(address string) bool {
	// One IPv6 customer has a whole /64 to come from.
	if ip := net.ParseIP(address); ip != nil && ip.To4() == nil {
		address = ip.Mask(net.CIDRMask(64, 128)).String()
	}
	now := time.Now()
	l.mu.Lock()
	defer l.mu.Unlock()
	a := l.known[address]
	if a == nil {
		if len(l.known) >= maxKnown {
			l.forget(now)
		}
		a = &allowance{left: l.burst, at: now}
		l.known[address] = a
	}
	a.left = min(l.burst, a.left+now.Sub(a.at).Seconds()*l.perSecond)
	a.at = now
	if a.left < 1 {
		return false
	}
	a.left--
	return true
}

// forget drops everyone back at a full allowance, or everyone if that frees nothing.
func (l *Limiter) forget(now time.Time) {
	for address, a := range l.known {
		if a.left+now.Sub(a.at).Seconds()*l.perSecond >= l.burst {
			delete(l.known, address)
		}
	}
	if len(l.known) >= maxKnown {
		clear(l.known)
	}
}
