package main

import (
	"bytes"
	"context"
	"crypto/subtle"
	"io"
	"net"
	"strconv"
	"time"
)

// dialFunc opens a connection to addr through the tunnel.
type dialFunc func(ctx context.Context, network, addr string) (net.Conn, error)

// serveSocks accepts SOCKS5 connections on ln. Only user/password login is accepted, and only CONNECT requests.
func serveSocks(ctx context.Context, ln net.Listener, user, pass string, dial dialFunc) {
	for {
		c, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			time.Sleep(50 * time.Millisecond)
			continue
		}
		go handleSocks(ctx, c, user, pass, dial)
	}
}

func socksReply(c net.Conn, code byte) {
	c.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
}

func handleSocks(ctx context.Context, c net.Conn, user, pass string, dial dialFunc) {
	defer c.Close()
	c.SetDeadline(time.Now().Add(20 * time.Second))

	// Greeting: only "user name and password" (method 2) is accepted.
	head := make([]byte, 2)
	if _, err := io.ReadFull(c, head); err != nil || head[0] != 5 {
		return
	}
	methods := make([]byte, head[1])
	if _, err := io.ReadFull(c, methods); err != nil {
		return
	}
	if !bytes.Contains(methods, []byte{2}) {
		c.Write([]byte{5, 0xFF})
		return
	}
	c.Write([]byte{5, 2})

	// Login (RFC 1929).
	ver := make([]byte, 2)
	if _, err := io.ReadFull(c, ver); err != nil || ver[0] != 1 {
		return
	}
	u := make([]byte, ver[1])
	if _, err := io.ReadFull(c, u); err != nil {
		return
	}
	plen := make([]byte, 1)
	if _, err := io.ReadFull(c, plen); err != nil {
		return
	}
	p := make([]byte, plen[0])
	if _, err := io.ReadFull(c, p); err != nil {
		return
	}
	okUser := subtle.ConstantTimeCompare(u, []byte(user))
	okPass := subtle.ConstantTimeCompare(p, []byte(pass))
	if okUser&okPass != 1 {
		c.Write([]byte{1, 1})
		return
	}
	c.Write([]byte{1, 0})

	// Request.
	req := make([]byte, 4)
	if _, err := io.ReadFull(c, req); err != nil || req[0] != 5 {
		return
	}
	if req[1] != 1 { // CONNECT only
		socksReply(c, 7)
		return
	}
	var host string
	switch req[3] {
	case 1:
		b := make([]byte, 4)
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		host = net.IP(b).String()
	case 3:
		l := make([]byte, 1)
		if _, err := io.ReadFull(c, l); err != nil {
			return
		}
		b := make([]byte, l[0])
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		host = string(b)
	case 4:
		b := make([]byte, 16)
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		host = net.IP(b).String()
	default:
		socksReply(c, 8)
		return
	}
	pb := make([]byte, 2)
	if _, err := io.ReadFull(c, pb); err != nil {
		return
	}
	addr := net.JoinHostPort(host, strconv.Itoa(int(pb[0])<<8|int(pb[1])))

	c.SetDeadline(time.Time{})
	dctx, cancel := context.WithTimeout(ctx, 60*time.Second)
	remote, err := dial(dctx, "tcp", addr)
	cancel()
	if err != nil {
		socksReply(c, 5)
		return
	}
	defer remote.Close()
	socksReply(c, 0)
	pipe(c, remote)
}

// pipe copies both ways. When one side finishes, the other gets a little time to finish too.
func pipe(a, b net.Conn) {
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			cw.CloseWrite()
		}
		done <- struct{}{}
	}
	go cp(a, b)
	go cp(b, a)
	<-done
	select {
	case <-done:
	case <-time.After(30 * time.Second):
	}
}
