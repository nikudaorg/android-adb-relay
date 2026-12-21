package relay

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func testStore(t *testing.T) *Store {
	t.Helper()
	dir := filepath.Join(t.TempDir(), "state")
	if e := Init(dir, "https://127.0.0.1"); e != nil {
		t.Fatal(e)
	}
	s, e := OpenStore(dir)
	if e != nil {
		t.Fatal(e)
	}
	return s
}
func freeBase(t *testing.T) int {
	t.Helper()
	for range 100 {
		random := make([]byte, 2)
		_, _ = rand.Read(random)
		candidate := 20000 + (int(random[0])*256+int(random[1]))%10000
		a, e := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", candidate))
		if e != nil {
			continue
		}
		p := a.Addr().(*net.TCPAddr).Port
		if p > 65534 {
			a.Close()
			continue
		}
		b, e := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", p+1))
		a.Close()
		if e == nil {
			b.Close()
			return p
		}
	}
	t.Fatal("no free adjacent ports")
	return 0
}
func testIdentity(t *testing.T, s *Store, base int) (Device, *tls.Config) {
	t.Helper()
	ticket, e := s.IssueTicket("test phone", base, time.Minute)
	if e != nil {
		t.Fatal(e)
	}
	key, e := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if e != nil {
		t.Fatal(e)
	}
	spki, _ := x509.MarshalPKIXPublicKey(&key.PublicKey)
	d, cert, e := s.Enroll(ticket.Token, spki)
	if e != nil {
		t.Fatal(e)
	}
	pair, e := tls.X509KeyPair(cert, pemKey(key))
	if e != nil {
		t.Fatal(e)
	}
	pool := x509.NewCertPool()
	pool.AddCert(s.CA)
	return d, &tls.Config{RootCAs: pool, Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS13}
}
func testHTTP(t *testing.T, s *Store) (*Server, *httptest.Server) {
	t.Helper()
	server := NewServer(s)
	tc, e := s.TLSConfig()
	if e != nil {
		t.Fatal(e)
	}
	httpServer := httptest.NewUnstartedServer(server.Handler())
	httpServer.TLS = tc
	httpServer.StartTLS()
	t.Cleanup(func() { server.Close(); httpServer.Close() })
	return server, httpServer
}
func TestEnrollmentAndIdentity(t *testing.T) {
	s := testStore(t)
	_, hs := testHTTP(t, s)
	pool := x509.NewCertPool()
	pool.AddCert(s.CA)
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: pool, MinVersion: tls.VersionTLS13}}, Timeout: 5 * time.Second}
	ticket, e := s.IssueTicket("phone", freeBase(t), time.Minute)
	if e != nil {
		t.Fatal(e)
	}
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	spki, _ := x509.MarshalPKIXPublicKey(&key.PublicKey)
	body, _ := json.Marshal(map[string]string{"token": ticket.Token, "publicKey": base64.StdEncoding.EncodeToString(spki)})
	for i, want := range []int{200, 403} {
		response, e := client.Post(hs.URL+"/v1/enroll", "application/json", bytes.NewReader(body))
		if e != nil {
			t.Fatal(e)
		}
		response.Body.Close()
		if response.StatusCode != want {
			t.Fatalf("attempt %d: status %d want %d", i, response.StatusCode, want)
		}
	}
	response, e := client.Get(hs.URL + "/v1/control")
	if e != nil {
		t.Fatal(e)
	}
	response.Body.Close()
	if response.StatusCode != 403 {
		t.Fatal("unauthenticated control accepted")
	}
	// Wrong CA must fail hostname/certificate validation, never trust all certificates.
	other := testStore(t)
	wrongPool := x509.NewCertPool()
	wrongPool.AddCert(other.CA)
	wrong := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: wrongPool}}, Timeout: 5 * time.Second}
	if r, e := wrong.Get(hs.URL + "/v1/control"); e == nil {
		r.Body.Close()
		t.Fatal("wrong CA trusted")
	}
}
func TestExpiredTicketAndRevocation(t *testing.T) {
	s := testStore(t)
	ticket, e := s.IssueTicket("expired", freeBase(t), time.Nanosecond)
	if e != nil {
		t.Fatal(e)
	}
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	spki, _ := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if _, _, e = s.Enroll(ticket.Token, spki); e == nil {
		t.Fatal("expired ticket accepted")
	}
	d, _ := testIdentity(t, s, freeBase(t))
	if e = s.Revoke(d.ID); e != nil {
		t.Fatal(e)
	}
	if _, e = s.Device(d.ID); e == nil {
		t.Fatal("revoked device authorized")
	}
	if e = s.Revoke("../../escape"); e == nil {
		t.Fatal("path traversal accepted")
	}
}
func TestConcurrentEnrollmentOneWinner(t *testing.T) {
	s := testStore(t)
	ticket, e := s.IssueTicket("concurrent", freeBase(t), time.Minute)
	if e != nil {
		t.Fatal(e)
	}
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	spki, _ := x509.MarshalPKIXPublicKey(&key.PublicKey)
	results := make(chan bool, 8)
	var wg sync.WaitGroup
	for range 8 {
		wg.Add(1)
		go func() { defer wg.Done(); _, _, e := s.Enroll(ticket.Token, spki); results <- e == nil }()
	}
	wg.Wait()
	close(results)
	winners := 0
	for ok := range results {
		if ok {
			winners++
		}
	}
	if winners != 1 {
		t.Fatalf("%d enrollment winners", winners)
	}
}
func TestTunnelBytesHalfCloseAndRevocation(t *testing.T) {
	s := testStore(t)
	base := freeBase(t)
	d, tc := testIdentity(t, s, base)
	_, hs := testHTTP(t, s)
	dialer := websocket.Dialer{TLSClientConfig: tc, HandshakeTimeout: 5 * time.Second}
	wsURL := strings.Replace(hs.URL, "https:", "wss:", 1)
	control, response, e := dialer.Dial(wsURL+"/v1/control", nil)
	if e != nil {
		if response != nil {
			body, _ := io.ReadAll(response.Body)
			t.Fatalf("control handshake %d: %s (%v)", response.StatusCode, body, e)
		}
		t.Fatal(e)
	}
	defer control.Close()
	var welcome Message
	if e = control.ReadJSON(&welcome); e != nil {
		t.Fatal(e)
	}
	if welcome.PairPort != base || welcome.ConnectPort != base+1 {
		t.Fatal("incorrect stable ports")
	}
	// Pairing route is unavailable before explicit readiness.
	closed, e := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", base), time.Second)
	if e != nil {
		t.Fatal(e)
	}
	_ = closed.SetReadDeadline(time.Now().Add(time.Second))
	b := make([]byte, 1)
	if _, e = closed.Read(b); e != io.EOF {
		t.Fatalf("pair route open before consent: %v", e)
	}
	closed.Close()
	if e = control.WriteJSON(Message{Type: "ready", ConnectReady: true}); e != nil {
		t.Fatal(e)
	}
	// This local target waits for FIN, then replies. A full close would lose the reply.
	target, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	defer target.Close()
	payload := bytes.Repeat([]byte{0, 1, 2, 255, 4, 5, 6, 7}, 200000)
	targetResult := make(chan error, 1)
	go func() {
		c, e := target.Accept()
		if e != nil {
			targetResult <- e
			return
		}
		defer c.Close()
		received, e := io.ReadAll(c)
		if e == nil && !bytes.Equal(received, payload) {
			e = fmt.Errorf("payload corrupted: %d", len(received))
		}
		if e == nil {
			e = writeAll(c, append([]byte("reply:"), received...))
		}
		targetResult <- e
	}()
	done := make(chan struct{})
	defer close(done)
	phoneResult := make(chan error, 1)
	controlReadDone := make(chan struct{})
	go func() {
		defer close(controlReadDone)
		for {
			var m Message
			if e := control.ReadJSON(&m); e != nil {
				return
			}
			if m.Type != "open" {
				continue
			}
			data, _, e := dialer.Dial(wsURL+"/v1/stream?id="+m.ID, nil)
			if e != nil {
				phoneResult <- e
				return
			}
			c, e := net.Dial("tcp", target.Addr().String())
			if e != nil {
				data.Close()
				phoneResult <- e
				return
			}
			e = Bridge(c, data, done)
			c.Close()
			data.Close()
			phoneResult <- e
		}
	}()
	// Wait for observable readiness in persisted status rather than sleeping a fixed duration.
	deadline := time.Now().Add(3 * time.Second)
	for {
		var status map[string]any
		_ = readJSON(filepath.Join(s.Dir, "status", d.ID+".json"), &status)
		if status["connectReady"] == true {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("ready not published")
		}
		time.Sleep(time.Millisecond)
	}
	local, e := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", base+1), time.Second)
	if e != nil {
		t.Fatal(e)
	}
	defer local.Close()
	_ = local.SetDeadline(time.Now().Add(15 * time.Second))
	if e = writeAll(local, payload); e != nil {
		t.Fatal(e)
	}
	if e = local.(*net.TCPConn).CloseWrite(); e != nil {
		t.Fatal(e)
	}
	reply, e := io.ReadAll(local)
	if e != nil {
		t.Fatal(e)
	}
	if !bytes.Equal(reply, append([]byte("reply:"), payload...)) {
		t.Fatalf("reply corrupted: %d", len(reply))
	}
	if e = <-targetResult; e != nil {
		t.Fatal(e)
	}
	if e = <-phoneResult; e != nil {
		t.Fatal(e)
	}
	// A different certificate cannot steal another phone's stream ID.
	_, tc2 := testIdentity(t, s, freeBase(t))
	otherDialer := websocket.Dialer{TLSClientConfig: tc2}
	if ws, response, e := otherDialer.Dial(wsURL+"/v1/stream?id="+strings.Repeat("0", 32), nil); e == nil {
		ws.Close()
		t.Fatal("cross-device stream accepted")
	} else if response == nil || response.StatusCode != 409 {
		t.Fatalf("unexpected rejection: %v", e)
	}
	if e = s.Revoke(d.ID); e != nil {
		t.Fatal(e)
	}
	select {
	case <-controlReadDone:
	case <-time.After(5 * time.Second):
		t.Fatal("revoked control remains open")
	}
	if ws, _, e := dialer.Dial(wsURL+"/v1/control", nil); e == nil {
		ws.Close()
		t.Fatal("revoked device reconnected")
	}
}

func TestServerRenewalPreservesPhoneTrust(t *testing.T) {
	s := testStore(t)
	old, err := s.TLSConfig()
	if err != nil {
		t.Fatal(err)
	}
	_, clientTLS := testIdentity(t, s, freeBase(t))
	if err = s.RenewServer(); err != nil {
		t.Fatal(err)
	}
	fresh, err := s.TLSConfig()
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Equal(old.Certificates[0].Certificate[0], fresh.Certificates[0].Certificate[0]) {
		t.Fatal("server identity was not renewed")
	}
	_, hs := testHTTP(t, s)
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: clientTLS}, Timeout: 5 * time.Second}
	response, err := client.Get(hs.URL + "/v1/control")
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if response.StatusCode != 400 {
		t.Fatalf("existing client failed after renewal: HTTP %d", response.StatusCode)
	}
}

func TestControlConnectUsesAssignedEndpoint(t *testing.T) {
	s := testStore(t)
	base := freeBase(t)
	_, tc := testIdentity(t, s, base)
	server, hs := testHTTP(t, s)
	// A fake adb checks the argv contract; it never touches a real ADB server.
	script := filepath.Join(t.TempDir(), "adb")
	body := fmt.Sprintf("#!/bin/sh\ncase \"$1\" in\nconnect) test \"$2\" = \"127.0.0.1:%d\";;\n-s) test \"$2\" = \"127.0.0.1:%d\" && test \"$3\" = get-state && echo device;;\n*) exit 9;;\nesac\n", base+1, base+1)
	if err := os.WriteFile(script, []byte(body), 0700); err != nil {
		t.Fatal(err)
	}
	server.Adb = script
	dialer := websocket.Dialer{TLSClientConfig: tc}
	control, _, err := dialer.Dial(strings.Replace(hs.URL, "https:", "wss:", 1)+"/v1/control", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer control.Close()
	var result Message
	result = Message{}
	if err = control.ReadJSON(&result); err != nil {
		t.Fatal(err)
	}
	if err = control.WriteJSON(Message{Type: "connect"}); err != nil {
		t.Fatal(err)
	}
	result = Message{}
	if err = control.ReadJSON(&result); err != nil {
		t.Fatal(err)
	}
	if result.Type != "connect-result" || result.Error == "" {
		t.Fatal("connect before readiness accepted")
	}
	if err = control.WriteJSON(Message{Type: "ready", ConnectReady: true}); err != nil {
		t.Fatal(err)
	}
	if err = control.WriteJSON(Message{Type: "connect", ID: "untrusted arbitrary address ignored"}); err != nil {
		t.Fatal(err)
	}
	result = Message{}
	if err = control.ReadJSON(&result); err != nil {
		t.Fatal(err)
	}
	if result.Type != "connect-result" || result.Error != "" {
		t.Fatalf("assigned endpoint failed: %+v", result)
	}
}
