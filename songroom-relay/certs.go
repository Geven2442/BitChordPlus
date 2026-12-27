package main

import (
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io/fs"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// Certs serves the certificate another program (Caddy, certbot) keeps for
// Domain somewhere under Dir, picking up a renewed one by itself.
type Certs struct {
	Dir    string
	Domain string

	mu      sync.Mutex
	current *tls.Certificate
	looked  time.Time
}

const lookAgain = 10 * time.Minute

func (c *Certs) Get(*tls.ClientHelloInfo) (*tls.Certificate, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.current != nil && time.Since(c.looked) < lookAgain {
		return c.current, nil
	}
	c.looked = time.Now()
	if found := c.find(); found != nil {
		c.current = found
	}
	if c.current == nil {
		return nil, fmt.Errorf("no certificate for %s under %s", c.Domain, c.Dir)
	}
	return c.current, nil
}

// find takes the certificate for the domain that lasts longest.
func (c *Certs) find() *tls.Certificate {
	var best *tls.Certificate
	_ = filepath.WalkDir(c.Dir, func(path string, entry fs.DirEntry, err error) error {
		if err != nil || entry.IsDir() {
			return nil
		}
		key := ""
		switch {
		case strings.HasSuffix(path, ".crt"): // Caddy
			key = strings.TrimSuffix(path, ".crt") + ".key"
		case entry.Name() == "fullchain.pem": // certbot
			key = filepath.Join(filepath.Dir(path), "privkey.pem")
		default:
			return nil
		}
		pair, err := tls.LoadX509KeyPair(path, key)
		if err != nil {
			return nil
		}
		if pair.Leaf == nil {
			if pair.Leaf, err = x509.ParseCertificate(pair.Certificate[0]); err != nil {
				return nil
			}
		}
		if pair.Leaf.VerifyHostname(c.Domain) == nil && (best == nil || pair.Leaf.NotAfter.After(best.Leaf.NotAfter)) {
			best = &pair
		}
		return nil
	})
	return best
}
