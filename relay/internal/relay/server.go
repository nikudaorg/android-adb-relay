package relay

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

type Message struct {
	Code         string `json:"code,omitempty"`
	Type         string `json:"type"`
	ID           string `json:"id,omitempty"`
	Kind         string `json:"kind,omitempty"`
	PairReady    bool   `json:"pairReady"`
	ConnectReady bool   `json:"connectReady"`
	PairPort     int    `json:"pairPort,omitempty"`
	ConnectPort  int    `json:"connectPort,omitempty"`
	Error        string `json:"error,omitempty"`
}
type Server struct {
	Adb         string
	Store       *Store
	mu          sync.Mutex
	sessions    map[string]*session
	enrollSlots chan struct{}
}
type session struct {
	pairing   bool
	server    *Server
	device    Device
	ws        *websocket.Conn
	writeMu   sync.Mutex
	mu        sync.Mutex
	ready     map[string]bool
	pending   map[string]chan *websocket.Conn
	active    map[net.Conn]bool
	listeners []net.Listener
	done      chan struct{}
	once      sync.Once
}

var upgrader = websocket.Upgrader{ReadBufferSize: 32768, WriteBufferSize: 32768, HandshakeTimeout: 10 * time.Second, CheckOrigin: func(r *http.Request) bool { return r.Header.Get("Origin") == "" }}

func NewServer(s *Store) *Server {
	return &Server{Adb: "adb", Store: s, sessions: map[string]*session{}, enrollSlots: make(chan struct{}, 8)}
}
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/v1/enroll", s.enroll)
	mux.HandleFunc("/v1/control", s.control)
	mux.HandleFunc("/v1/stream", s.stream)
	return mux
}
func (s *Server) enroll(w http.ResponseWriter, r *http.Request) {
	if r.Method != "POST" {
		http.Error(w, "POST required", 405)
		return
	}
	select {
	case s.enrollSlots <- struct{}{}:
		defer func() { <-s.enrollSlots }()
	default:
		http.Error(w, "busy; retry", 429)
		return
	}
	var request struct {
		Token     string `json:"token"`
		PublicKey string `json:"publicKey"`
	}
	r.Body = http.MaxBytesReader(w, r.Body, 16384)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if e := dec.Decode(&request); e != nil {
		http.Error(w, "invalid enrollment body", 400)
		return
	}
	spki, e := base64.StdEncoding.DecodeString(request.PublicKey)
	if e != nil {
		http.Error(w, "invalid key", 400)
		return
	}
	d, cert, e := s.Store.Enroll(request.Token, spki)
	if e != nil {
		http.Error(w, "enrollment rejected: use a new unexpired ticket", 403)
		return
	}
	log.Printf("enrolled device=%s name=%q", d.ID, d.Name)
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{"id": d.ID, "certificate": string(cert), "pairPort": d.PairPort, "connectPort": d.ConnectPort})
}
func (s *Server) authenticate(r *http.Request) (Device, error) {
	if r.TLS == nil || len(r.TLS.VerifiedChains) == 0 || len(r.TLS.PeerCertificates) == 0 {
		return Device{}, errors.New("client certificate required")
	}
	cert := r.TLS.PeerCertificates[0]
	d, e := s.Store.Device(cert.SerialNumber.Text(16))
	if e != nil {
		return d, e
	}
	if cert.Subject.CommonName != d.ID {
		return d, errors.New("certificate identity mismatch")
	}
	return d, nil
}
func (s *Server) control(w http.ResponseWriter, r *http.Request) {
	d, e := s.authenticate(r)
	if e != nil {
		http.Error(w, "unauthorized", 403)
		return
	}
	// One control session per identity. Reserve identity before upgrading/binding.
	ss := &session{server: s, device: d, ready: map[string]bool{}, pending: map[string]chan *websocket.Conn{}, active: map[net.Conn]bool{}, done: make(chan struct{})}
	s.mu.Lock()
	if s.sessions[d.ID] != nil {
		s.mu.Unlock()
		http.Error(w, "device already connected", 409)
		return
	}
	s.sessions[d.ID] = ss
	s.mu.Unlock()
	defer func() {
		ss.close()
		s.mu.Lock()
		if s.sessions[d.ID] == ss {
			delete(s.sessions, d.ID)
		}
		s.mu.Unlock()
	}()
	for _, port := range []int{d.PairPort, d.ConnectPort} {
		ln, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", port))
		if err != nil {
			http.Error(w, "localhost port unavailable", 503)
			return
		}
		ss.listeners = append(ss.listeners, ln)
	}
	ws, e := upgrader.Upgrade(w, r, nil)
	if e != nil {
		return
	}
	ss.ws = ws
	ws.SetReadLimit(8192)
	_ = ws.SetReadDeadline(time.Now().Add(45 * time.Second))
	ws.SetPongHandler(func(string) error { return ws.SetReadDeadline(time.Now().Add(45 * time.Second)) })
	if e = ss.send(Message{Type: "welcome", ID: d.ID, PairPort: d.PairPort, ConnectPort: d.ConnectPort}); e != nil {
		return
	}
	for i, kind := range []string{"pair", "connect"} {
		go ss.accept(ss.listeners[i], kind)
	}
	ss.status(true)
	go ss.watch()
	log.Printf("online device=%s pair=127.0.0.1:%d connect=127.0.0.1:%d", d.ID, d.PairPort, d.ConnectPort)
	for {
		var m Message
		if e = ws.ReadJSON(&m); e != nil {
			return
		}
		switch m.Type {
		case "connect":
			ss.mu.Lock()
			allowed := ss.ready["connect"] && !ss.pairing
			if allowed {
				ss.pairing = true
			}
			ss.mu.Unlock()
			if !allowed {
				_ = ss.send(Message{Type: "connect-result", Error: "Connection endpoint is not ready."})
				continue
			}
			go ss.connectADB()
		case "pair":
			if len(m.Code) != 6 || strings.Trim(m.Code, "0123456789") != "" {
				_ = ss.send(Message{Type: "pair-result", Error: "Enter the six-digit code from Android Settings."})
				continue
			}
			ss.mu.Lock()
			allowed := ss.ready["pair"] && !ss.pairing
			if allowed {
				ss.pairing = true
			}
			ss.mu.Unlock()
			if !allowed {
				_ = ss.send(Message{Type: "pair-result", Error: "Open Android’s pairing dialog and enable pairing in the app."})
				continue
			}
			go ss.pairADB(m.Code)

		case "ready":
			ss.mu.Lock()
			ss.ready["pair"] = m.PairReady
			ss.ready["connect"] = m.ConnectReady
			ss.mu.Unlock()
			ss.status(true)
		case "error":
			ss.mu.Lock()
			ch := ss.pending[m.ID]
			delete(ss.pending, m.ID)
			ss.mu.Unlock()
			if ch != nil {
				select {
				case ch <- nil:
				default:
				}
			}
		default:
			return
		}
	}
}
func (ss *session) send(m Message) error {
	ss.writeMu.Lock()
	defer ss.writeMu.Unlock()
	if ss.ws == nil {
		return errors.New("control not connected")
	}
	_ = ss.ws.SetWriteDeadline(time.Now().Add(10 * time.Second))
	return ss.ws.WriteJSON(m)
}
func (ss *session) status(online bool) {
	ss.mu.Lock()
	p, c := ss.ready["pair"], ss.ready["connect"]
	ss.mu.Unlock()
	_ = WriteJSON(filepath.Join(ss.server.Store.Dir, "status", ss.device.ID+".json"), map[string]any{"online": online, "pairReady": online && p, "connectReady": online && c, "updated": time.Now().UTC(), "pid": os.Getpid()})
}
func (ss *session) close() {
	ss.once.Do(func() {
		close(ss.done)
		for _, ln := range ss.listeners {
			_ = ln.Close()
		}
		if ss.ws != nil {
			_ = ss.ws.Close()
		}
		ss.mu.Lock()
		for c := range ss.active {
			_ = c.Close()
		}
		for _, ch := range ss.pending {
			select {
			case ch <- nil:
			default:
			}
		}
		ss.pending = map[string]chan *websocket.Conn{}
		ss.mu.Unlock()
		ss.status(false)
	})
}
func (ss *session) watch() {
	tick := time.NewTicker(2 * time.Second)
	defer tick.Stop()
	n := 0
	for {
		select {
		case <-ss.done:
			return
		case <-tick.C:
			if _, e := ss.server.Store.Device(ss.device.ID); e != nil {
				ss.close()
				return
			}
			n++
			if n%7 == 0 {
				ss.status(true)
				ss.writeMu.Lock()
				e := ss.ws.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second))
				ss.writeMu.Unlock()
				if e != nil {
					ss.close()
					return
				}
			}
		}
	}
}
func (ss *session) accept(ln net.Listener, kind string) {
	for {
		c, e := ln.Accept()
		if e != nil {
			return
		}
		ss.mu.Lock()
		if !ss.ready[kind] || len(ss.active) >= 16 {
			ss.mu.Unlock()
			_ = c.Close()
			continue
		}
		ss.active[c] = true
		ss.mu.Unlock()
		go ss.forward(c, kind)
	}
}
func (ss *session) forward(c net.Conn, kind string) {
	defer func() { _ = c.Close(); ss.mu.Lock(); delete(ss.active, c); ss.mu.Unlock() }()
	b := make([]byte, 16)
	if _, e := rand.Read(b); e != nil {
		return
	}
	id := hex.EncodeToString(b)
	ch := make(chan *websocket.Conn)
	ss.mu.Lock()
	ss.pending[id] = ch
	ss.mu.Unlock()
	defer func() { ss.mu.Lock(); delete(ss.pending, id); ss.mu.Unlock() }()
	if e := ss.send(Message{Type: "open", ID: id, Kind: kind}); e != nil {
		return
	}
	timer := time.NewTimer(12 * time.Second)
	defer timer.Stop()
	var ws *websocket.Conn
	select {
	case ws = <-ch:
	case <-timer.C:
		return
	case <-ss.done:
		return
	}
	if ws == nil {
		return
	}
	defer ws.Close()
	_ = Bridge(c, ws, ss.done)
}
func (s *Server) stream(w http.ResponseWriter, r *http.Request) {
	d, e := s.authenticate(r)
	if e != nil {
		http.Error(w, "unauthorized", 403)
		return
	}
	id := r.URL.Query().Get("id")
	if len(id) != 32 {
		http.Error(w, "invalid stream", 400)
		return
	}
	s.mu.Lock()
	ss := s.sessions[d.ID]
	s.mu.Unlock()
	if ss == nil {
		http.Error(w, "no active session", 409)
		return
	}
	ss.mu.Lock()
	ch := ss.pending[id]
	delete(ss.pending, id)
	ss.mu.Unlock()
	if ch == nil {
		http.Error(w, "unknown or used stream", 403)
		return
	}
	ws, e := upgrader.Upgrade(w, r, nil)
	if e != nil {
		select {
		case ch <- nil:
		default:
		}
		return
	}
	select {
	case ch <- ws:
	case <-ss.done:
		ws.Close()
		return
	case <-time.After(12 * time.Second):
		ws.Close()
		return
	}
	// The owner closes the websocket when the TCP stream finishes. This handler must
	// not read: Gorilla permits one reader, owned by Bridge.
}

// Bridge carries opaque TCP bytes. "eof" is a directional FIN; the other direction
// remains usable. This matters for ADB shell/file-transfer streams.
func Bridge(c net.Conn, ws *websocket.Conn, done <-chan struct{}) error {
	ws.SetReadLimit(65536)
	_ = ws.SetReadDeadline(time.Now().Add(60 * time.Second))
	ws.SetPongHandler(func(string) error { return ws.SetReadDeadline(time.Now().Add(60 * time.Second)) })
	var writeMu sync.Mutex
	results := make(chan error, 2)
	finished := make(chan struct{})
	defer close(finished)
	go func() {
		tick := time.NewTicker(20 * time.Second)
		defer tick.Stop()
		for {
			select {
			case <-finished:
				return
			case <-done:
				_ = ws.Close()
				_ = c.Close()
				return
			case <-tick.C:
				if e := ws.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second)); e != nil {
					_ = ws.Close()
					_ = c.Close()
					return
				}
			}
		}
	}()
	go func() {
		b := make([]byte, 32768)
		for {
			n, e := c.Read(b)
			if n > 0 {
				writeMu.Lock()
				_ = ws.SetWriteDeadline(time.Now().Add(15 * time.Second))
				err := ws.WriteMessage(websocket.BinaryMessage, b[:n])
				writeMu.Unlock()
				if err != nil {
					results <- err
					return
				}
			}
			if e != nil {
				if e == io.EOF {
					writeMu.Lock()
					err := ws.WriteMessage(websocket.TextMessage, []byte("eof"))
					writeMu.Unlock()
					results <- err
				} else {
					results <- e
				}
				return
			}
		}
	}()
	go func() {
		for {
			kind, b, e := ws.ReadMessage()
			if e != nil {
				results <- e
				return
			}
			_ = ws.SetReadDeadline(time.Now().Add(60 * time.Second))
			switch kind {
			case websocket.BinaryMessage:
				_ = c.SetWriteDeadline(time.Now().Add(15 * time.Second))
				if e = writeAll(c, b); e != nil {
					results <- e
					return
				}
			case websocket.TextMessage:
				if string(b) != "eof" {
					results <- errors.New("invalid stream control")
					return
				}
				if tcp, ok := c.(*net.TCPConn); ok {
					results <- tcp.CloseWrite()
				} else {
					results <- nil
				}
				return
			default:
				results <- errors.New("invalid stream frame")
				return
			}
		}
	}()
	first := <-results
	if first != nil {
		_ = ws.Close()
		_ = c.Close()
		<-results
		return first
	}
	select {
	case e := <-results:
		return e
	case <-done:
		_ = ws.Close()
		_ = c.Close()
		<-results
		return context.Canceled
	}
}
func writeAll(w io.Writer, b []byte) error {
	for len(b) > 0 {
		n, e := w.Write(b)
		if e != nil {
			return e
		}
		if n == 0 {
			return io.ErrShortWrite
		}
		b = b[n:]
	}
	return nil
}
func (s *Server) Close() {
	s.mu.Lock()
	all := make([]*session, 0, len(s.sessions))
	for _, ss := range s.sessions {
		all = append(all, ss)
	}
	s.mu.Unlock()
	for _, ss := range all {
		ss.close()
	}
}

func (ss *session) pairADB(code string) {
	result := Message{Type: "pair-result"}
	defer func() { ss.mu.Lock(); ss.pairing = false; ss.mu.Unlock(); _ = ss.send(result) }()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	go func() {
		select {
		case <-ss.done:
			cancel()
		case <-ctx.Done():
		}
	}()
	cmd := exec.CommandContext(ctx, ss.server.Adb, "pair", fmt.Sprintf("127.0.0.1:%d", ss.device.PairPort))
	cmd.Stdin = strings.NewReader(code + "\n")
	// Never send subprocess output back: it may include pairing material.
	output, e := cmd.CombinedOutput()
	if e != nil || !strings.Contains(string(output), "Successfully paired") {
		result.Error = "ADB pairing failed. Keep the pairing dialog open, check the code, and ensure adb is installed on the server."
		return
	}
	log.Printf("paired device=%s", ss.device.ID)
}

// The phone can ask only to connect its assigned localhost endpoint; no command,
// address or executable is accepted from control messages.
func (ss *session) connectADB() {
	result := Message{Type: "connect-result"}
	defer func() { ss.mu.Lock(); ss.pairing = false; ss.mu.Unlock(); _ = ss.send(result) }()
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	go func() {
		select {
		case <-ss.done:
			cancel()
		case <-ctx.Done():
		}
	}()
	endpoint := fmt.Sprintf("127.0.0.1:%d", ss.device.ConnectPort)
	_, err := exec.CommandContext(ctx, ss.server.Adb, "connect", endpoint).CombinedOutput()
	if err == nil {
		var output []byte
		output, err = exec.CommandContext(ctx, ss.server.Adb, "-s", endpoint, "get-state").CombinedOutput()
		if strings.TrimSpace(string(output)) != "device" {
			err = errors.New("ADB not ready")
		}
	}
	if err != nil {
		result.Error = "ADB is not paired or the local endpoint is unavailable."
		return
	}
	log.Printf("adb-ready device=%s", ss.device.ID)
}
