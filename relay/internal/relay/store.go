package relay

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"
)

type Config struct {
	URL string `json:"url"`
}
type Enrollment struct {
	Version int    `json:"version"`
	URL     string `json:"url"`
	CA      string `json:"ca"`
	Token   string `json:"token"`
}
type Ticket struct {
	Name        string    `json:"name"`
	Expires     time.Time `json:"expires"`
	PairPort    int       `json:"pairPort"`
	ConnectPort int       `json:"connectPort"`
}
type Device struct {
	ID          string    `json:"id"`
	Name        string    `json:"name"`
	PairPort    int       `json:"pairPort"`
	ConnectPort int       `json:"connectPort"`
	Expires     time.Time `json:"expires"`
}
type Store struct {
	Dir   string
	CA    *x509.Certificate
	Key   *ecdsa.PrivateKey
	CAPEM []byte
}

func WriteJSON(path string, value any) error {
	b, err := json.MarshalIndent(value, "", "  ")
	if err != nil {
		return err
	}
	return WritePrivate(path, append(b, '\n'))
}
func WritePrivate(path string, b []byte) error {
	f, err := os.CreateTemp(filepath.Dir(path), ".tmp-*")
	if err != nil {
		return err
	}
	tmp := f.Name()
	defer os.Remove(tmp)
	if err = f.Chmod(0600); err == nil {
		_, err = f.Write(b)
	}
	if err == nil {
		err = f.Sync()
	}
	closeErr := f.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(tmp, path)
}
func readJSON(path string, v any) error {
	b, e := os.ReadFile(path)
	if e != nil {
		return e
	}
	return json.Unmarshal(b, v)
}
func serial() *big.Int {
	n, e := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if e != nil {
		panic(e)
	}
	return n
}
func pemCert(b []byte) []byte { return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: b}) }
func pemKey(k *ecdsa.PrivateKey) []byte {
	b, e := x509.MarshalPKCS8PrivateKey(k)
	if e != nil {
		panic(e)
	}
	return pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: b})
}

func Init(dir, publicURL string) error {
	u, e := url.Parse(publicURL)
	if e != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") {
		return errors.New("URL must be https://hostname[:port] with no path, credentials, query, or fragment")
	}
	if e = os.MkdirAll(dir, 0700); e != nil {
		return e
	}
	if e = os.Chmod(dir, 0700); e != nil {
		return e
	}
	// Never overwrite an existing identity, including a partially initialized directory.
	guard, e := os.OpenFile(filepath.Join(dir, ".initialized"), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if e != nil {
		return fmt.Errorf("directory already initialized (or initialization interrupted): %w", e)
	}
	guard.Close()
	for _, sub := range []string{"tickets", "devices", "revoked", "status"} {
		if e = os.MkdirAll(filepath.Join(dir, sub), 0700); e != nil {
			return e
		}
	}
	key, e := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if e != nil {
		return e
	}
	now := time.Now()
	ca := &x509.Certificate{SerialNumber: serial(), Subject: pkix.Name{CommonName: "ADB Relay private CA"}, NotBefore: now.Add(-5 * time.Minute), NotAfter: now.AddDate(10, 0, 0), IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign | x509.KeyUsageCRLSign}
	der, e := x509.CreateCertificate(rand.Reader, ca, ca, &key.PublicKey, key)
	if e != nil {
		return e
	}
	ca, e = x509.ParseCertificate(der)
	if e != nil {
		return e
	}
	serverKey, e := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if e != nil {
		return e
	}
	cert := &x509.Certificate{SerialNumber: serial(), Subject: pkix.Name{CommonName: u.Hostname()}, NotBefore: now.Add(-5 * time.Minute), NotAfter: now.AddDate(1, 0, 0), KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	if ip := net.ParseIP(u.Hostname()); ip != nil {
		cert.IPAddresses = []net.IP{ip}
	} else {
		cert.DNSNames = []string{u.Hostname()}
	}
	serverDER, e := x509.CreateCertificate(rand.Reader, cert, ca, &serverKey.PublicKey, key)
	if e != nil {
		return e
	}
	for name, b := range map[string][]byte{"ca.pem": pemCert(der), "ca-key.pem": pemKey(key), "server.pem": pemCert(serverDER), "server-key.pem": pemKey(serverKey)} {
		if e = WritePrivate(filepath.Join(dir, name), b); e != nil {
			return e
		}
	}
	return WriteJSON(filepath.Join(dir, "config.json"), Config{URL: strings.TrimRight(publicURL, "/")})
}
func OpenStore(dir string) (*Store, error) {
	b, e := os.ReadFile(filepath.Join(dir, "ca.pem"))
	if e != nil {
		return nil, e
	}
	block, _ := pem.Decode(b)
	if block == nil {
		return nil, errors.New("invalid CA PEM")
	}
	ca, e := x509.ParseCertificate(block.Bytes)
	if e != nil {
		return nil, e
	}
	kb, e := os.ReadFile(filepath.Join(dir, "ca-key.pem"))
	if e != nil {
		return nil, e
	}
	block, _ = pem.Decode(kb)
	if block == nil {
		return nil, errors.New("invalid CA key")
	}
	key, e := x509.ParsePKCS8PrivateKey(block.Bytes)
	if e != nil {
		return nil, e
	}
	ec, ok := key.(*ecdsa.PrivateKey)
	if !ok {
		return nil, errors.New("CA key must be EC")
	}
	return &Store{dir, ca, ec, b}, nil
}
func (s *Store) TLSConfig() (*tls.Config, error) {
	cert, e := tls.LoadX509KeyPair(filepath.Join(s.Dir, "server.pem"), filepath.Join(s.Dir, "server-key.pem"))
	if e != nil {
		return nil, e
	}
	pool := x509.NewCertPool()
	pool.AddCert(s.CA)
	return &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{cert}, ClientCAs: pool, ClientAuth: tls.VerifyClientCertIfGiven, NextProtos: []string{"http/1.1"}}, nil
}
func (s *Store) IssueTicket(name string, basePort int, lifetime time.Duration) (Enrollment, error) {
	if strings.TrimSpace(name) == "" || len(name) > 80 {
		return Enrollment{}, errors.New("name must contain 1–80 bytes")
	}
	if basePort < 1024 || basePort > 65534 {
		return Enrollment{}, errors.New("base-port must be 1024–65534")
	}
	if lifetime <= 0 || lifetime > 24*time.Hour {
		return Enrollment{}, errors.New("ticket lifetime must be positive and at most 24h")
	}
	// Reserve against enrolled devices and unexpired outstanding enrollment tickets.
	files, _ := filepath.Glob(filepath.Join(s.Dir, "devices", "*.json"))
	for _, f := range files {
		var d Device
		if e := readJSON(f, &d); e != nil {
			return Enrollment{}, e
		}
		if _, authErr := s.Device(d.ID); authErr != nil {
			continue
		}
		if overlaps(basePort, d.PairPort, d.ConnectPort) {
			return Enrollment{}, errors.New("ports already assigned to a device; choose another base-port")
		}
	}
	files, _ = filepath.Glob(filepath.Join(s.Dir, "tickets", "*.json"))
	for _, f := range files {
		var t Ticket
		if e := readJSON(f, &t); e != nil {
			return Enrollment{}, e
		}
		if time.Now().Before(t.Expires) && overlaps(basePort, t.PairPort, t.ConnectPort) {
			return Enrollment{}, errors.New("ports reserved by an enrollment ticket; choose another base-port")
		}
	}
	b := make([]byte, 32)
	if _, e := rand.Read(b); e != nil {
		return Enrollment{}, e
	}
	token := hex.EncodeToString(b)
	ticket := Ticket{name, time.Now().Add(lifetime), basePort, basePort + 1}
	if e := WriteJSON(s.ticketPath(token), ticket); e != nil {
		return Enrollment{}, e
	}
	var c Config
	if e := readJSON(filepath.Join(s.Dir, "config.json"), &c); e != nil {
		return Enrollment{}, e
	}
	return Enrollment{1, c.URL, string(s.CAPEM), token}, nil
}
func overlaps(base, a, b int) bool { return base == a || base == b || base+1 == a || base+1 == b }
func (s *Store) ticketPath(token string) string {
	h := sha256.Sum256([]byte(token))
	return filepath.Join(s.Dir, "tickets", hex.EncodeToString(h[:])+".json")
}
func (s *Store) Enroll(token string, spki []byte) (Device, []byte, error) {
	if len(token) != 64 {
		return Device{}, nil, errors.New("invalid enrollment")
	}
	pub, e := x509.ParsePKIXPublicKey(spki)
	if e != nil {
		return Device{}, nil, errors.New("invalid public key")
	}
	ec, ok := pub.(*ecdsa.PublicKey)
	if !ok || ec.Curve != elliptic.P256() {
		return Device{}, nil, errors.New("expected P-256 public key")
	}
	// Atomic rename makes each ticket one-use even with concurrent requests/processes.
	path := s.ticketPath(token)
	claim := path + ".claimed"
	if e = os.Rename(path, claim); e != nil {
		return Device{}, nil, errors.New("enrollment expired or already used")
	}
	defer os.Remove(claim)
	var ticket Ticket
	if e = readJSON(claim, &ticket); e != nil {
		return Device{}, nil, e
	}
	if time.Now().After(ticket.Expires) {
		return Device{}, nil, errors.New("enrollment expired or already used")
	}
	n := serial()
	d := Device{n.Text(16), ticket.Name, ticket.PairPort, ticket.ConnectPort, time.Now().AddDate(1, 0, 0)}
	cert := &x509.Certificate{SerialNumber: n, Subject: pkix.Name{CommonName: d.ID}, NotBefore: time.Now().Add(-5 * time.Minute), NotAfter: d.Expires, KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth}}
	der, e := x509.CreateCertificate(rand.Reader, cert, s.CA, pub, s.Key)
	if e != nil {
		return Device{}, nil, e
	}
	if e = WriteJSON(filepath.Join(s.Dir, "devices", d.ID+".json"), d); e != nil {
		return Device{}, nil, e
	}
	return d, pemCert(der), nil
}
func validID(id string) bool {
	if len(id) == 0 || len(id) > 32 {
		return false
	}
	_, e := hex.DecodeString(strings.Repeat("0", len(id)%2) + id)
	return e == nil
}
func (s *Store) Device(id string) (Device, error) {
	var d Device
	if !validID(id) {
		return d, errors.New("invalid device ID")
	}
	e := readJSON(filepath.Join(s.Dir, "devices", id+".json"), &d)
	if e != nil {
		return d, e
	}
	if _, e = os.Stat(filepath.Join(s.Dir, "revoked", id)); e == nil {
		return d, errors.New("device revoked")
	} else if !os.IsNotExist(e) {
		return d, e
	}
	if time.Now().After(d.Expires) {
		return d, errors.New("device certificate expired")
	}
	return d, nil
}
func (s *Store) Revoke(id string) error {
	if !validID(id) {
		return errors.New("invalid device ID")
	}
	if _, e := os.Stat(filepath.Join(s.Dir, "devices", id+".json")); e != nil {
		return e
	}
	return WritePrivate(filepath.Join(s.Dir, "revoked", id), []byte(time.Now().UTC().Format(time.RFC3339)))
}
func (s *Store) Devices() ([]map[string]any, error) {
	files, e := filepath.Glob(filepath.Join(s.Dir, "devices", "*.json"))
	if e != nil {
		return nil, e
	}
	out := []map[string]any{}
	for _, f := range files {
		var d Device
		if e = readJSON(f, &d); e != nil {
			return nil, e
		}
		_, authErr := s.Device(d.ID)
		var st map[string]any
		_ = readJSON(filepath.Join(s.Dir, "status", d.ID+".json"), &st)
		out = append(out, map[string]any{"device": d, "authorized": authErr == nil, "session": st})
	}
	return out, nil
}

// RenewServer preserves the enrollment CA and URL, so existing phones continue
// trusting the endpoint. Restart the service after both files have been written.
func (s *Store) RenewServer() error {
	var config Config
	if err := readJSON(filepath.Join(s.Dir, "config.json"), &config); err != nil {
		return err
	}
	u, err := url.Parse(config.URL)
	if err != nil {
		return err
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return err
	}
	now := time.Now()
	until := now.AddDate(1, 0, 0)
	if until.After(s.CA.NotAfter) {
		until = s.CA.NotAfter
	}
	if !until.After(now.Add(24 * time.Hour)) {
		return errors.New("CA is expiring; provision a new CA and re-enroll phones")
	}
	cert := &x509.Certificate{SerialNumber: serial(), Subject: pkix.Name{CommonName: u.Hostname()}, NotBefore: now.Add(-5 * time.Minute), NotAfter: until, KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	if ip := net.ParseIP(u.Hostname()); ip != nil {
		cert.IPAddresses = []net.IP{ip}
	} else {
		cert.DNSNames = []string{u.Hostname()}
	}
	der, err := x509.CreateCertificate(rand.Reader, cert, s.CA, &key.PublicKey, s.Key)
	if err != nil {
		return err
	}
	if err = WritePrivate(filepath.Join(s.Dir, "server-key.pem"), pemKey(key)); err != nil {
		return err
	}
	return WritePrivate(filepath.Join(s.Dir, "server.pem"), pemCert(der))
}
