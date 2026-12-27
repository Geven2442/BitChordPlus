// Command relay lets a BitChord+ 點歌房 (song room) be reached from any network.
// The phone that plays connects out to it; guests open the room's page on it, and
// it passes their few requests to the phone and the answers back. It plays
// nothing, stores nothing on disk and never talks to YouTube.
package main

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"log"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	qrcode "github.com/skip2/go-qrcode"
)

func main() {
	log.SetFlags(log.LstdFlags)
	command := "serve"
	if len(os.Args) > 1 {
		command = os.Args[1]
	}
	var err error
	switch command {
	case "serve":
		err = serve()
	case "link":
		err = printLink()
	case "check":
		err = check()
	default:
		err = fmt.Errorf("unknown command %q (serve, link or check)", command)
	}
	if err != nil {
		log.Fatal(err)
	}
}

func env(name, fallback string) string {
	if value := strings.TrimSpace(os.Getenv(name)); value != "" {
		return value
	}
	return fallback
}

// minKey keeps a guessable key from ever protecting a server on the internet.
const minKey = 24

func hostKey() (string, error) {
	key := env("HOST_KEY", "")
	if len(key) < minKey {
		return "", fmt.Errorf("HOST_KEY must be set to at least %d characters", minKey)
	}
	return key, nil
}

// publicURL is the address guests use, without a trailing slash.
func publicURL() (*url.URL, error) {
	parsed, err := url.Parse(strings.TrimRight(env("PUBLIC_URL", ""), "/"))
	if err != nil || parsed.Scheme != "https" || parsed.Host == "" || parsed.Path != "" {
		return nil, errors.New("PUBLIC_URL must look like https://example.com or https://example.com:8443")
	}
	return parsed, nil
}

func serve() error {
	key, err := hostKey()
	if err != nil {
		return err
	}
	public, err := publicURL()
	if err != nil {
		return err
	}
	rooms, err := strconv.Atoi(env("MAX_ROOMS", "5"))
	if err != nil || rooms < 1 {
		return errors.New("MAX_ROOMS must be a number above 0")
	}
	relay := NewRelay(key, rooms, env("TRUST_PROXY", "") == "1")
	server := &http.Server{
		Addr:              ":" + env("PORT", "8443"),
		Handler:           relay,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       20 * time.Second,
		WriteTimeout:      40 * time.Second,
		IdleTimeout:       2 * time.Minute,
		MaxHeaderBytes:    16 << 10,
		// Scanners knocking on a public port would fill the log otherwise.
		ErrorLog: log.New(quiet{}, "", 0),
	}

	stop, cancel := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer cancel()
	go func() {
		<-stop.Done()
		bye, done := context.WithTimeout(context.Background(), 3*time.Second)
		defer done()
		_ = server.Shutdown(bye)
	}()

	if directory := env("CERT_DIR", ""); directory != "" {
		certs := &Certs{Dir: directory, Domain: public.Hostname()}
		if _, err := certs.Get(nil); err != nil {
			return err
		}
		server.TLSConfig = &tls.Config{MinVersion: tls.VersionTLS12, GetCertificate: certs.Get}
		log.Printf("serving %s on port %s", public, env("PORT", "8443"))
		err = server.ListenAndServeTLS("", "")
	} else {
		log.Printf("serving %s over plain HTTP on port %s: put an HTTPS proxy in front", public, env("PORT", "8443"))
		err = server.ListenAndServe()
	}
	if errors.Is(err, http.ErrServerClosed) {
		return nil
	}
	return err
}

type quiet struct{}

func (quiet) Write(p []byte) (int, error) { return len(p), nil }

// printLink shows what the phone needs: the address with the key after a '#',
// which browsers keep to themselves, so it ends up in no log.
func printLink() error {
	key, err := hostKey()
	if err != nil {
		return err
	}
	public, err := publicURL()
	if err != nil {
		return err
	}
	link := public.String() + "/setup#" + key
	code, err := qrcode.New(link, qrcode.Low)
	if err != nil {
		return err
	}
	fmt.Println(code.ToSmallString(false))
	fmt.Println(link)
	return nil
}

// check is the container's health check.
func check() error {
	scheme := "http"
	if env("CERT_DIR", "") != "" {
		scheme = "https"
	}
	client := &http.Client{
		Timeout: 5 * time.Second,
		// This process's own port, by an address no certificate names.
		Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}},
	}
	answer, err := client.Get(scheme + "://127.0.0.1:" + env("PORT", "8443") + "/healthz")
	if err != nil {
		return err
	}
	defer answer.Body.Close()
	if answer.StatusCode != http.StatusOK {
		return fmt.Errorf("status %d", answer.StatusCode)
	}
	return nil
}
