// Command soar-helper runs a Soar DNS-tunnel client and offers it to the app as a local, password-protected
// SOCKS5 proxy. The user name and password come from the environment (ETERNAL_SOCKS_USER / ETERNAL_SOCKS_PASS),
// never from the command line.
package main

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"os"
	"os/signal"
	"strings"
	"syscall"

	"github.com/getlantern/soar"
)

func decodeKey(s string) (ed25519.PublicKey, error) {
	s = strings.TrimSpace(s)
	if b, err := hex.DecodeString(s); err == nil && len(b) == ed25519.PublicKeySize {
		return ed25519.PublicKey(b), nil
	}
	for _, enc := range []*base64.Encoding{base64.StdEncoding, base64.RawStdEncoding, base64.URLEncoding, base64.RawURLEncoding} {
		if b, err := enc.DecodeString(s); err == nil && len(b) == ed25519.PublicKeySize {
			return ed25519.PublicKey(b), nil
		}
	}
	return nil, errors.New("the key must be 32 bytes, written in hex or base64")
}

func fail(format string, args ...any) {
	fmt.Fprintf(os.Stderr, "soar-helper: "+format+"\n", args...)
	os.Exit(1)
}

func main() {
	zone := flag.String("zone", "", "the tunnel domain")
	key := flag.String("key", "", "the server's public key (hex or base64)")
	resolvers := flag.String("resolvers", "", "comma separated resolvers as ip:port")
	discovery := flag.String("discovery", "", "country code for built-in resolver discovery, for example IR")
	listen := flag.String("listen", "127.0.0.1:1080", "local address for the SOCKS5 proxy (loopback only)")
	flag.Parse()

	user, pass := os.Getenv("ETERNAL_SOCKS_USER"), os.Getenv("ETERNAL_SOCKS_PASS")
	if user == "" || pass == "" {
		fail("missing proxy login")
	}
	if *zone == "" {
		fail("missing -zone")
	}
	host, _, err := net.SplitHostPort(*listen)
	if err != nil || (host != "127.0.0.1" && host != "::1") {
		fail("-listen must be a loopback address")
	}
	pub, err := decodeKey(*key)
	if err != nil {
		fail("%v", err)
	}

	cfg := soar.Config{
		Zone:      *zone,
		ServerKey: pub,
		Logger:    slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelInfo})),
	}
	for _, r := range strings.Split(*resolvers, ",") {
		if r = strings.TrimSpace(r); r != "" {
			cfg.Resolvers = append(cfg.Resolvers, []string{r})
		}
	}
	if *discovery != "" {
		cfg.Discovery = soar.Discovery{Enabled: true, Country: strings.ToUpper(*discovery)}
	}
	if len(cfg.Resolvers) == 0 && !cfg.Discovery.Enabled {
		fail("give -resolvers or -discovery")
	}

	client, err := soar.NewClient(cfg)
	if err != nil {
		fail("could not start the tunnel: %v", err)
	}
	defer client.Close()

	ln, err := net.Listen("tcp", *listen)
	if err != nil {
		fail("could not listen: %v", err)
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	go func() {
		<-ctx.Done()
		ln.Close()
	}()
	fmt.Fprintln(os.Stderr, "soar-helper: ready")
	serveSocks(ctx, ln, user, pass, client.DialContext)
}
