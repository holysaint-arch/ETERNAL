package main

import (
	"context"
	"io"
	"net"
	"testing"
	"time"
)

func startEcho(t *testing.T) string {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil { t.Fatal(err) }
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil { return }
			go func() { defer c.Close(); io.Copy(c, c) }()
		}
	}()
	t.Cleanup(func() { ln.Close() })
	return ln.Addr().String()
}

func startSocks(t *testing.T) string {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil { t.Fatal(err) }
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(func() { cancel(); ln.Close() })
	var d net.Dialer
	go serveSocks(ctx, ln, "alice", "s3cret", d.DialContext)
	return ln.Addr().String()
}

func login(c net.Conn, user, pass string) (byte, error) {
	c.Write([]byte{5, 1, 2})
	r := make([]byte, 2)
	if _, err := io.ReadFull(c, r); err != nil { return 0xFF, err }
	msg := append([]byte{1, byte(len(user))}, user...)
	msg = append(msg, byte(len(pass)))
	msg = append(msg, pass...)
	c.Write(msg)
	a := make([]byte, 2)
	if _, err := io.ReadFull(c, a); err != nil { return 0xFF, err }
	return a[1], nil
}

func TestConnectAndEcho(t *testing.T) {
	echo, socks := startEcho(t), startSocks(t)
	c, err := net.Dial("tcp", socks)
	if err != nil { t.Fatal(err) }
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	if st, err := login(c, "alice", "s3cret"); err != nil || st != 0 { t.Fatalf("login failed: %v %v", st, err) }
	host, portStr, _ := net.SplitHostPort(echo)
	ip := net.ParseIP(host).To4()
	var port int
	for _, ch := range portStr { port = port*10 + int(ch-'0') }
	req := []byte{5, 1, 0, 1, ip[0], ip[1], ip[2], ip[3], byte(port >> 8), byte(port)}
	c.Write(req)
	rep := make([]byte, 10)
	if _, err := io.ReadFull(c, rep); err != nil || rep[1] != 0 { t.Fatalf("connect failed: %v %v", rep, err) }
	c.Write([]byte("hello"))
	got := make([]byte, 5)
	if _, err := io.ReadFull(c, got); err != nil || string(got) != "hello" { t.Fatalf("echo failed: %q %v", got, err) }
}

func TestWrongPasswordRejected(t *testing.T) {
	socks := startSocks(t)
	c, _ := net.Dial("tcp", socks)
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	if st, _ := login(c, "alice", "nope"); st == 0 { t.Fatal("wrong password was accepted") }
}

func TestKeyDecoding(t *testing.T) {
	hexKey := "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
	if _, err := decodeKey(hexKey); err != nil { t.Fatal(err) }
	if _, err := decodeKey("ABEiM0RVZneImaq7zN3u/wARIjNEVWZ3iJmqu8zd7v8="); err != nil { t.Fatal(err) }
	if _, err := decodeKey("tooshort"); err == nil { t.Fatal("short key accepted") }
}
