package main

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	_ "embed"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

const (
	maxBody    = 8 << 10   // what a guest may send
	maxAnswer  = 512 << 10 // what the phone may send, its page included
	maxPending = 64        // guests' requests one phone may have open at once
	answerIn   = 20 * time.Second
	pingEvery  = 25 * time.Second
	silentFor  = 65 * time.Second
	// A phone that dropped off keeps its room this long, so guests wait for it
	// instead of being told it closed.
	keepAway = 10 * time.Minute
	// After this server restarts it knows no rooms; until phones have had time
	// to come back, an unknown room is "away" rather than "gone".
	settling = 2 * time.Minute
)

var (
	codeShape   = regexp.MustCompile(`^[a-z0-9]{8}$`)
	tokenShape  = regexp.MustCompile(`^[a-z0-9]{8,64}$`)
	deviceShape = regexp.MustCompile(`^[a-z0-9]{16,40}$`)

	//go:embed setup.html
	setupPage []byte
	//go:embed closed.html
	closedPage string
)

// The guests' calls that are passed on; anything else is not a room's.
var calls = map[string]string{
	"join": http.MethodPost, "state": http.MethodGet, "search": http.MethodGet, "add": http.MethodPost, "remove": http.MethodPost,
}

// fromPhone is anything the phone says: first its room (Code and Page), then
// answers by ID, and Bye when the room is closed for good.
type fromPhone struct {
	Code string `json:"code,omitempty"`
	Page string `json:"page,omitempty"`
	Bye  bool   `json:"bye,omitempty"`

	ID     uint64 `json:"id,omitempty"`
	Status int    `json:"status,omitempty"`
	Body   string `json:"body,omitempty"`
}

type toPhone struct {
	Ready bool `json:"ready,omitempty"`

	ID    uint64            `json:"id,omitempty"`
	Call  string            `json:"call,omitempty"`
	From  string            `json:"from,omitempty"`
	Token string            `json:"token,omitempty"`
	Query map[string]string `json:"query,omitempty"`
	Body  string            `json:"body,omitempty"`
}

type room struct {
	page string
	line *line // nil while the phone is away
	left time.Time
}

// line is one connection from a phone.
type line struct {
	conn    *websocket.Conn
	writing sync.Mutex
	gone    chan struct{}
	closing sync.Once

	mu      sync.Mutex
	next    uint64
	pending map[uint64]chan fromPhone
}

func (l *line) close() {
	l.closing.Do(func() {
		close(l.gone)
		_ = l.conn.Close()
	})
}

func (l *line) send(message toPhone) error {
	l.writing.Lock()
	defer l.writing.Unlock()
	_ = l.conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	return l.conn.WriteJSON(message)
}

var (
	errBusy = errors.New("busy")
	errAway = errors.New("away")
)

func (l *line) ask(ctx context.Context, message toPhone) (fromPhone, error) {
	answer := make(chan fromPhone, 1)
	l.mu.Lock()
	if len(l.pending) >= maxPending {
		l.mu.Unlock()
		return fromPhone{}, errBusy
	}
	l.next++
	message.ID = l.next
	l.pending[message.ID] = answer
	l.mu.Unlock()
	defer func() {
		l.mu.Lock()
		delete(l.pending, message.ID)
		l.mu.Unlock()
	}()

	if err := l.send(message); err != nil {
		l.close()
		return fromPhone{}, errAway
	}
	late := time.NewTimer(answerIn)
	defer late.Stop()
	select {
	case got := <-answer:
		return got, nil
	case <-l.gone:
	case <-late.C:
	case <-ctx.Done():
	}
	return fromPhone{}, errAway
}

// Relay is the whole server.
type Relay struct {
	key        [32]byte
	maxRooms   int
	trustProxy bool
	started    time.Time
	upgrader   websocket.Upgrader

	mu     sync.Mutex
	rooms  map[string]*room
	closed map[string]time.Time // rooms whose phone said bye, until settling is over

	all    *Limiter // everything from one address
	wrong  *Limiter // rooms that aren't there, and wrong keys
	joined *Limiter // names taken
}

func NewRelay(key string, maxRooms int, trustProxy bool) *Relay {
	return &Relay{
		key:        sha256.Sum256([]byte(key)),
		maxRooms:   maxRooms,
		trustProxy: trustProxy,
		started:    time.Now(),
		rooms:      map[string]*room{},
		closed:     map[string]time.Time{},
		upgrader:   websocket.Upgrader{HandshakeTimeout: 10 * time.Second, EnableCompression: true},
		// A whole party can sit behind one address, each page asking every 2.5 s.
		all:    NewLimiter(200, 40),
		wrong:  NewLimiter(20, 0.1),
		joined: NewLimiter(50, 0.2),
	}
}

func (s *Relay) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	header := w.Header()
	header.Set("Cache-Control", "no-store")
	header.Set("X-Content-Type-Options", "nosniff")
	header.Set("Referrer-Policy", "no-referrer")
	header.Set("X-Robots-Tag", "noindex")
	if r.URL.Path == "/healthz" {
		answer(w, http.StatusOK, `{"ok":true}`)
		return
	}
	from := s.address(r)
	if !s.all.Allow(from) {
		fail(w, http.StatusTooManyRequests, "slow")
		return
	}
	switch {
	case r.URL.Path == "/host":
		s.host(w, r, from)
	case r.URL.Path == "/setup" && r.Method == http.MethodGet:
		sendPage(w, http.StatusOK, setupPage)
	case strings.HasPrefix(r.URL.Path, "/r/"):
		s.guest(w, r, from)
	default:
		fail(w, http.StatusNotFound, "gone")
	}
}

// ---- Guests ----------------------------------------------------------------

func (s *Relay) guest(w http.ResponseWriter, r *http.Request, from string) {
	code, call, _ := strings.Cut(strings.TrimPrefix(r.URL.Path, "/r/"), "/")
	page, line, known := s.find(code)
	if !known {
		status, reason := http.StatusNotFound, "gone"
		if !s.wrong.Allow(from) {
			status, reason = http.StatusTooManyRequests, "slow"
		} else if codeShape.MatchString(code) && time.Since(s.started) < settling && !s.wasClosed(code) {
			status, reason = http.StatusServiceUnavailable, "away"
		}
		if call == "" && r.Method == http.MethodGet && reason != "slow" {
			// Somebody opening the link, who should read words.
			sendPage(w, status, []byte(strings.Replace(closedPage, "__AWAY__", strconv.FormatBool(reason == "away"), 1)))
			return
		}
		fail(w, status, reason)
		return
	}
	if call == "" {
		if r.Method != http.MethodGet {
			fail(w, http.StatusMethodNotAllowed, "bad")
			return
		}
		sendPage(w, http.StatusOK, []byte(page))
		return
	}
	if method, ok := calls[call]; !ok {
		fail(w, http.StatusNotFound, "bad")
		return
	} else if r.Method != method {
		fail(w, http.StatusMethodNotAllowed, "bad")
		return
	}
	if call == "join" && !s.joined.Allow(from) {
		fail(w, http.StatusTooManyRequests, "slow")
		return
	}
	if line == nil {
		fail(w, http.StatusServiceUnavailable, "away")
		return
	}

	ask := toPhone{Call: call, From: from}
	// Everyone in one house comes from one address, so a device says which it is.
	if device := r.Header.Get("X-Room-Device"); deviceShape.MatchString(device) {
		ask.From = "d:" + device
	}
	if token := r.Header.Get("X-Room-Token"); tokenShape.MatchString(token) {
		ask.Token = token
	}
	query := r.URL.Query()
	for _, name := range []string{"q", "v", "e"} {
		if value := query.Get(name); value != "" && len(value) <= 600 {
			if ask.Query == nil {
				ask.Query = map[string]string{}
			}
			ask.Query[name] = value
		}
	}
	if r.Method == http.MethodPost {
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
		if err != nil {
			fail(w, http.StatusBadRequest, "bad")
			return
		}
		ask.Body = string(body)
	}
	got, err := line.ask(r.Context(), ask)
	switch {
	case errors.Is(err, errBusy):
		fail(w, http.StatusTooManyRequests, "slow")
	case err != nil:
		fail(w, http.StatusServiceUnavailable, "away")
	case got.Status < 200 || got.Status > 599 || !json.Valid([]byte(got.Body)):
		fail(w, http.StatusBadGateway, "failed")
	default:
		answer(w, got.Status, got.Body)
	}
}

func (s *Relay) find(code string) (page string, line *line, known bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.sweep()
	found, ok := s.rooms[code]
	if !ok {
		return "", nil, false
	}
	return found.page, found.line, true
}

func (s *Relay) wasClosed(code string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	_, was := s.closed[code]
	return was
}

// sweep forgets the rooms whose phone never came back. Call with mu held.
func (s *Relay) sweep() {
	for code, room := range s.rooms {
		if room.line == nil && time.Since(room.left) > keepAway {
			delete(s.rooms, code)
		}
	}
	for code, at := range s.closed {
		if time.Since(at) > settling {
			delete(s.closed, code)
		}
	}
}

// ---- The phone that plays --------------------------------------------------

func (s *Relay) host(w http.ResponseWriter, r *http.Request, from string) {
	given := sha256.Sum256([]byte(strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")))
	if subtle.ConstantTimeCompare(given[:], s.key[:]) != 1 {
		if !s.wrong.Allow(from) {
			fail(w, http.StatusTooManyRequests, "slow")
			return
		}
		fail(w, http.StatusUnauthorized, "key")
		return
	}
	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	// The server's own read and write limits are for guests' short requests.
	_ = conn.NetConn().SetDeadline(time.Time{})
	conn.SetReadLimit(maxAnswer)
	line := &line{conn: conn, gone: make(chan struct{}), pending: map[uint64]chan fromPhone{}}
	defer line.close()

	alive := func(string) error { return conn.SetReadDeadline(time.Now().Add(silentFor)) }
	_ = conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	var hello fromPhone
	if conn.ReadJSON(&hello) != nil || !codeShape.MatchString(hello.Code) || hello.Page == "" {
		return
	}
	if !s.arrive(hello, line) {
		_ = conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(4001, "full"), time.Now().Add(5*time.Second))
		return
	}
	defer s.leave(hello.Code, line)
	log.Printf("a phone opened its room")
	if line.send(toPhone{Ready: true}) != nil {
		return
	}

	conn.SetPongHandler(alive)
	conn.SetPingHandler(func(data string) error {
		_ = alive("")
		return conn.WriteControl(websocket.PongMessage, []byte(data), time.Now().Add(5*time.Second))
	})
	_ = alive("")
	go func() {
		tick := time.NewTicker(pingEvery)
		defer tick.Stop()
		for {
			select {
			case <-tick.C:
				if conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second)) != nil {
					line.close()
					return
				}
			case <-line.gone:
				return
			}
		}
	}()

	for {
		var said fromPhone
		if conn.ReadJSON(&said) != nil {
			return
		}
		_ = alive("")
		if said.Bye {
			s.forget(hello.Code, line)
			log.Printf("a phone closed its room")
			return
		}
		line.mu.Lock()
		waiting := line.pending[said.ID]
		delete(line.pending, said.ID)
		line.mu.Unlock()
		if waiting != nil {
			waiting <- said
		}
	}
}

// arrive puts the phone's room up, or brings it back; false when there is no space.
func (s *Relay) arrive(hello fromPhone, line *line) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.sweep()
	old, back := s.rooms[hello.Code]
	if !back && len(s.rooms) >= s.maxRooms {
		// One nobody is behind any more makes way first.
		oldest := ""
		for code, room := range s.rooms {
			if room.line == nil && (oldest == "" || room.left.Before(s.rooms[oldest].left)) {
				oldest = code
			}
		}
		if oldest == "" {
			return false
		}
		delete(s.rooms, oldest)
	}
	if back && old.line != nil {
		go old.line.close() // The same phone, back before its old connection timed out.
	}
	s.rooms[hello.Code] = &room{page: hello.Page, line: line}
	return true
}

func (s *Relay) leave(code string, line *line) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if room, ok := s.rooms[code]; ok && room.line == line {
		room.line, room.left = nil, time.Now()
	}
}

func (s *Relay) forget(code string, line *line) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if room, ok := s.rooms[code]; ok && room.line == line {
		delete(s.rooms, code)
		s.closed[code] = time.Now()
	}
}

// ---- Plumbing --------------------------------------------------------------

func (s *Relay) address(r *http.Request) string {
	if s.trustProxy {
		// The last entry is the proxy's own; anything before it is the caller's say-so.
		list := strings.Split(r.Header.Get("X-Forwarded-For"), ",")
		if ip := net.ParseIP(strings.TrimSpace(list[len(list)-1])); ip != nil {
			return ip.String()
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

func sendPage(w http.ResponseWriter, status int, page []byte) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Content-Security-Policy",
		"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src https: data:; "+
			"connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
	w.WriteHeader(status)
	_, _ = w.Write(page)
}

func answer(w http.ResponseWriter, status int, body string) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_, _ = io.WriteString(w, body)
}

func fail(w http.ResponseWriter, status int, reason string) {
	answer(w, status, `{"error":"`+reason+`"}`)
}
