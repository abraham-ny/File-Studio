package main

import (
	"context"
	"encoding/binary"
	"net"
	"strings"
)

// A minimal mDNS responder that answers A queries for one name, such as filestudio.local, with the
// computer's private IPv4 addresses. It is best effort: it needs UDP port 5353 and a resolver that uses mDNS
// (macOS, iOS, Windows 10+ and most Linux setups do; Android browsers often do not).

var mdnsGroup = &net.UDPAddr{IP: net.IPv4(224, 0, 0, 251), Port: 5353}

// mdnsQuestionMatches reports whether the DNS message asks for an A record of the name.
func mdnsQuestionMatches(msg []byte, name string) bool {
	if len(msg) < 12 || msg[2]&0x80 != 0 { // too short, or a response
		return false
	}
	count := int(binary.BigEndian.Uint16(msg[4:6]))
	pos := 12
	for i := 0; i < count; i++ {
		var labels []string
		for {
			if pos >= len(msg) {
				return false
			}
			l := int(msg[pos])
			if l == 0 {
				pos++
				break
			}
			if l&0xC0 != 0 || pos+1+l > len(msg) { // compression pointers are not used in queries we answer
				return false
			}
			labels = append(labels, string(msg[pos+1:pos+1+l]))
			pos += 1 + l
		}
		if pos+4 > len(msg) {
			return false
		}
		qtype := binary.BigEndian.Uint16(msg[pos : pos+2])
		pos += 4
		if strings.EqualFold(strings.Join(labels, "."), name) && (qtype == 1 || qtype == 255) {
			return true
		}
	}
	return false
}

// mdnsAnswer builds a response with one A record per address.
func mdnsAnswer(name string, ips []net.IP) []byte {
	var b []byte
	b = append(b, 0, 0, 0x84, 0, 0, 0, byte(len(ips)>>8), byte(len(ips)), 0, 0, 0, 0)
	var nameBytes []byte
	for _, l := range strings.Split(name, ".") {
		nameBytes = append(nameBytes, byte(len(l)))
		nameBytes = append(nameBytes, l...)
	}
	nameBytes = append(nameBytes, 0)
	for _, ip := range ips {
		v4 := ip.To4()
		if v4 == nil {
			continue
		}
		b = append(b, nameBytes...)
		b = append(b, 0, 1, 0x80, 1) // type A, class IN with the cache-flush bit
		b = append(b, 0, 0, 0, 120)  // time to live: two minutes
		b = append(b, 0, 4)
		b = append(b, v4...)
	}
	return b
}

// serveMDNS answers until the context ends. It returns an error if the name cannot be offered.
func serveMDNS(ctx context.Context, name string, ips func() []net.IP) error {
	conn, err := net.ListenMulticastUDP("udp4", nil, mdnsGroup)
	if err != nil {
		return err
	}
	go func() { <-ctx.Done(); _ = conn.Close() }()
	send := func() {
		if list := ips(); len(list) > 0 {
			_, _ = conn.WriteToUDP(mdnsAnswer(name, list), mdnsGroup)
		}
	}
	send() // announce
	go func() {
		buf := make([]byte, 1500)
		for {
			n, _, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if mdnsQuestionMatches(buf[:n], name) {
				send()
			}
		}
	}()
	return nil
}
