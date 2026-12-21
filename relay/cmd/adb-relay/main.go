package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"adbrelay/internal/relay"
)

func main() {
	if e := run(os.Args[1:]); e != nil {
		log.Print(e)
		os.Exit(1)
	}
}
func run(args []string) error {
	if len(args) == 0 {
		return fmt.Errorf("usage: adb-relay {init|enroll|serve|status|revoke|renew-server} [options]")
	}
	f := flag.NewFlagSet(args[0], flag.ContinueOnError)
	dir := f.String("dir", ".relay", "private state directory")
	publicURL := f.String("url", "", "public HTTPS URL (init)")
	name := f.String("name", "phone", "device label (enroll)")
	base := f.Int("base-port", 37101, "pair port; connect uses next port (enroll)")
	ttl := f.Duration("ttl", 15*time.Minute, "one-use enrollment lifetime")
	out := f.String("out", "", "write enrollment JSON privately to file (enroll)")
	adbPath := f.String("adb", "adb", "adb executable used for phone-initiated pairing (serve)")
	listen := f.String("listen", ":8443", "public TLS listen address (serve)")
	id := f.String("id", "", "device ID (revoke)")
	if e := f.Parse(args[1:]); e != nil {
		return e
	}
	if f.NArg() != 0 {
		return fmt.Errorf("unexpected arguments")
	}
	if args[0] == "init" {
		if e := relay.Init(*dir, *publicURL); e != nil {
			return e
		}
		fmt.Println("Initialized private CA and server identity. Keep the state directory private.")
		return nil
	}
	s, e := relay.OpenStore(*dir)
	if e != nil {
		return e
	}
	switch args[0] {
	case "renew-server":
		if e = s.RenewServer(); e != nil {
			return e
		}
		fmt.Println("Server certificate renewed. Restart the relay service to load it.")
		return nil
	case "enroll":
		if *out == "" {
			return fmt.Errorf("--out is required; enrollment contains a temporary secret")
		}
		if _, e = os.Stat(*out); !os.IsNotExist(e) {
			return fmt.Errorf("output already exists or cannot be accessed")
		}
		enrollment, e := s.IssueTicket(*name, *base, *ttl)
		if e != nil {
			return e
		}
		if e = relay.WriteJSON(*out, enrollment); e != nil {
			return e
		}
		fmt.Printf("Wrote one-use enrollment to %s (expires in %s). Import on the phone; do not put it in chat or git.\n", *out, *ttl)
		return nil
	case "status":
		d, e := s.Devices()
		if e != nil {
			return e
		}
		b, e := json.MarshalIndent(d, "", "  ")
		if e != nil {
			return e
		}
		fmt.Println(string(b))
		return nil
	case "revoke":
		if e = s.Revoke(*id); e != nil {
			return e
		}
		fmt.Println("Device revoked; active session closes within two seconds.")
		return nil
	case "serve":
		tc, e := s.TLSConfig()
		if e != nil {
			return e
		}
		relayServer := relay.NewServer(s)
		relayServer.Adb = *adbPath
		defer relayServer.Close()
		server := &http.Server{Addr: *listen, Handler: relayServer.Handler(), TLSConfig: tc, ReadHeaderTimeout: 10 * time.Second, ReadTimeout: 20 * time.Second, IdleTimeout: 60 * time.Second, MaxHeaderBytes: 16384}
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer stop()
		go func() {
			<-ctx.Done()
			relayServer.Close()
			shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			_ = server.Shutdown(shutdown)
		}()
		log.Printf("TLS relay listening %s; ADB ports bind only to 127.0.0.1", *listen)
		e = server.ListenAndServeTLS("", "")
		if e == http.ErrServerClosed {
			return nil
		}
		return e
	default:
		return fmt.Errorf("unknown command %q", args[0])
	}
}
