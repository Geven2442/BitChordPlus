package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

const testKey = "a-key-long-enough-for-a-test"

func start(t *testing.T, rooms int) (*Relay, string) {
	t.Helper()
	relay := NewRelay(testKey, rooms, false)
	relay.started = time.Now().Add(-time.Hour)
	server := httptest.NewServer(relay)
	t.Cleanup(server.Close)
	return relay, server.URL
}

func dial(base, key string) (*websocket.Conn, *http.Response, error) {
	return websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(base, "http")+"/host", http.Header{"Authorization": {"Bearer " + key}})
}

// phone opens a room that answers every call with what it was asked.
func phone(t *testing.T, base, code string) *websocket.Conn {
	t.Helper()
	conn, _, err := dial(base, testKey)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	conn.WriteJSON(fromPhone{Code: code, Page: "<title>" + code + "</title>"})
	var ready toPhone
	if err := conn.ReadJSON(&ready); err != nil || !ready.Ready {
		t.Fatalf("not ready: %v", err)
	}
	go func() {
		for {
			var ask toPhone
			if conn.ReadJSON(&ask) != nil {
				return
			}
			if ask.Query["q"] == "silent" {
				continue
			}
			if ask.Query["q"] == "bye" {
				conn.WriteJSON(fromPhone{Bye: true})
				return
			}
			conn.WriteJSON(fromPhone{ID: ask.ID, Status: 200, Body: `{"call":"` + ask.Call + `","from":"` + ask.From + `","token":"` + ask.Token + `","q":"` + ask.Query["q"] + `","n":` + itoa(len(ask.Body)) + `}`})
		}
	}()
	return conn
}

func itoa(n int) string { return big.NewInt(int64(n)).String() }

func call(t *testing.T, method, url, body string, headers ...string) (int, string) {
	t.Helper()
	request, _ := http.NewRequest(method, url, strings.NewReader(body))
	for i := 0; i+1 < len(headers); i += 2 {
		request.Header.Set(headers[i], headers[i+1])
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	text, _ := io.ReadAll(response.Body)
	return response.StatusCode, string(text)
}

func want(t *testing.T, what string, status int, text string, wantStatus int, wantText string) {
	t.Helper()
	if status != wantStatus || !strings.Contains(text, wantText) {
		t.Errorf("%s: got %d %s, want %d containing %s", what, status, text, wantStatus, wantText)
	}
}

func TestOnlyTheKeyOpensARoom(t *testing.T) {
	_, base := start(t, 5)
	for _, key := range []string{"", "wrong", testKey + "x"} {
		if _, response, err := dial(base, key); err == nil || response.StatusCode != http.StatusUnauthorized {
			t.Errorf("key %q was let in", key)
		}
	}
	for i := 0; i < 30; i++ {
		dial(base, "guess")
	}
	if _, response, _ := dial(base, "guess"); response.StatusCode != http.StatusTooManyRequests {
		t.Errorf("guessing went on: %d", response.StatusCode)
	}
	phone(t, base, "abcdefgh") // The right key still works from there.
}

func TestGuestsReachTheirRoomAndNothingElse(t *testing.T) {
	_, base := start(t, 5)
	phone(t, base, "roomaaaa")
	phone(t, base, "roombbbb")
	room := base + "/r/roomaaaa"

	status, text := call(t, "GET", room, "")
	want(t, "page", status, text, 200, "roomaaaa")
	status, text = call(t, "GET", room+"/search?q=wild&x=1", "", "X-Room-Token", "abcdefgh1234", "X-Room-Device", "0123456789abcdef")
	want(t, "search", status, text, 200, `"call":"search","from":"d:0123456789abcdef","token":"abcdefgh1234","q":"wild"`)
	status, text = call(t, "POST", room+"/join", `{"name":"x"}`, "X-Room-Token", `"}{`, "X-Room-Device", "no")
	want(t, "join", status, text, 200, `"from":"127.0.0.1","token":"","q":"","n":12`)

	status, text = call(t, "POST", room+"/add", strings.Repeat("x", maxBody+1))
	want(t, "too big", status, text, 400, "bad")
	status, text = call(t, "GET", room+"/add", "")
	want(t, "wrong method", status, text, 405, "bad")
	status, text = call(t, "GET", room+"/../../etc", "")
	want(t, "climbing out", status, text, 404, "bad")
	status, text = call(t, "GET", room+"/secrets", "")
	want(t, "unknown call", status, text, 404, "bad")
	status, text = call(t, "GET", base+"/r/nosuchrm/state", "")
	want(t, "unknown room", status, text, 404, "gone")
	status, text = call(t, "GET", base+"/r/nosuchrm", "")
	want(t, "unknown page", status, text, 404, "var away=false")
	status, text = call(t, "GET", base+"/", "")
	want(t, "root", status, text, 404, "gone")
	status, text = call(t, "GET", base+"/setup", "")
	want(t, "setup", status, text, 200, "bitchord://songroom")
	if strings.Contains(text, testKey) {
		t.Error("the setup page gives the key away")
	}
}

func TestAPhoneThatDropsOffKeepsItsRoom(t *testing.T) {
	relay, base := start(t, 5)
	first := phone(t, base, "roomaaaa")
	room := base + "/r/roomaaaa"
	first.Close()
	eventually(t, func() bool { s, _ := call(t, "GET", room+"/state", ""); return s == 503 })
	status, text := call(t, "GET", room, "")
	want(t, "page while away", status, text, 200, "roomaaaa")

	phone(t, base, "roomaaaa")
	status, text = call(t, "GET", room+"/state", "")
	want(t, "back", status, text, 200, "state")

	// Closed on purpose, it is gone at once.
	call(t, "GET", room+"/search?q=bye", "")
	eventually(t, func() bool { s, _ := call(t, "GET", room+"/state", ""); return s == 404 })

	// Just restarted, the server can't tell closed from not back yet.
	relay.started = time.Now()
	status, text = call(t, "GET", room+"/state", "")
	want(t, "closed since the restart", status, text, 404, "gone")
	room = base + "/r/roombbbb"
	status, text = call(t, "GET", room+"/state", "")
	want(t, "after a restart", status, text, 503, "away")
	status, text = call(t, "GET", room, "")
	want(t, "page after a restart", status, text, 503, "var away=true")
}

func TestAReconnectReplacesTheOldConnection(t *testing.T) {
	_, base := start(t, 1)
	phone(t, base, "roomaaaa")
	phone(t, base, "roomaaaa")
	time.Sleep(100 * time.Millisecond)
	status, text := call(t, "GET", base+"/r/roomaaaa/state", "")
	want(t, "after reconnecting", status, text, 200, "state")
}

func TestRoomsAreCountedAndAbandonedOnesMakeWay(t *testing.T) {
	relay, base := start(t, 1)
	first := phone(t, base, "roomaaaa")
	conn, _, err := dial(base, testKey)
	if err != nil {
		t.Fatal(err)
	}
	conn.WriteJSON(fromPhone{Code: "roombbbb", Page: "x"})
	if err := conn.ReadJSON(&toPhone{}); !websocket.IsCloseError(err, 4001) {
		t.Errorf("a second room got in: %v", err)
	}
	first.Close()
	eventually(t, func() bool { _, line, known := relay.find("roomaaaa"); return known && line == nil })
	phone(t, base, "roombbbb")
}

func TestAPhoneThatDoesNotAnswerDoesNotBlockOthers(t *testing.T) {
	_, base := start(t, 1)
	conn := phone(t, base, "roomaaaa")
	done := make(chan int)
	go func() { s, _ := call(t, "GET", base+"/r/roomaaaa/search?q=silent", ""); done <- s }()
	time.Sleep(100 * time.Millisecond)
	status, text := call(t, "GET", base+"/r/roomaaaa/state", "")
	want(t, "meanwhile", status, text, 200, "state")
	conn.Close()
	select {
	case s := <-done:
		if s != 503 {
			t.Errorf("got %d", s)
		}
	case <-time.After(3 * time.Second):
		t.Error("still waiting after the phone left")
	}
}

func TestOneAddressCannotFlood(t *testing.T) {
	_, base := start(t, 1)
	phone(t, base, "roomaaaa")
	slow := 0
	for i := 0; i < 80; i++ {
		if s, _ := call(t, "POST", base+"/r/roomaaaa/join", "{}"); s == 429 {
			slow++
		}
	}
	if slow < 25 {
		t.Errorf("only %d of 80 joins were refused", slow)
	}
	limiter := NewLimiter(1, 0.001)
	if !limiter.Allow("2001:db8::1") || limiter.Allow("2001:db8::2") || !limiter.Allow("2001:db8:0:1::1") {
		t.Error("IPv6 is not counted by /64")
	}
}

func TestForwardedAddressIsTheProxysOwn(t *testing.T) {
	relay := NewRelay(testKey, 1, true)
	request := httptest.NewRequest("GET", "/", nil)
	request.Header.Set("X-Forwarded-For", "1.1.1.1, 203.0.113.9")
	if got := relay.address(request); got != "203.0.113.9" {
		t.Error(got)
	}
	relay.trustProxy = false
	if got := relay.address(request); got != "192.0.2.1" {
		t.Error(got)
	}
}

func TestTheNewestCertificateForTheDomainIsUsed(t *testing.T) {
	directory := t.TempDir()
	write := func(sub, domain string, days int) {
		key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		template := &x509.Certificate{SerialNumber: big.NewInt(int64(days)), Subject: pkix.Name{CommonName: domain}, DNSNames: []string{domain},
			NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().AddDate(0, 0, days)}
		der, _ := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
		raw, _ := x509.MarshalECPrivateKey(key)
		folder := filepath.Join(directory, sub, domain)
		os.MkdirAll(folder, 0o700)
		os.WriteFile(filepath.Join(folder, domain+".crt"), pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o600)
		os.WriteFile(filepath.Join(folder, domain+".key"), pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: raw}), 0o600)
	}
	certs := &Certs{Dir: directory, Domain: "a.example"}
	if _, err := certs.Get(nil); err == nil {
		t.Error("made one up")
	}
	write("old", "a.example", 10)
	write("other", "b.example", 90)
	certs.looked = time.Time{}
	if got, err := certs.Get(nil); err != nil || got.Leaf.SerialNumber.Int64() != 10 {
		t.Fatalf("%v %v", got, err)
	}
	write("new", "a.example", 60)
	certs.looked = time.Time{}
	if got, _ := certs.Get(nil); got.Leaf.SerialNumber.Int64() != 60 {
		t.Error("did not pick up the renewed one")
	}
}

func eventually(t *testing.T, ok func() bool) {
	t.Helper()
	for i := 0; i < 50; i++ {
		if ok() {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Error("never happened")
}
