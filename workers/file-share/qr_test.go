package main

import (
	"os"
	"strings"
	"testing"
)

func TestQRStructure(t *testing.T) {
	for _, text := range []string{"http://192.168.1.20:8765/?k=abc", strings.Repeat("x", 100), strings.Repeat("y", 200)} {
		m, err := qrEncode(text)
		if err != nil {
			t.Fatal(err)
		}
		n := len(m)
		if (n-17)%4 != 0 || n < 21 || n > 57 {
			t.Fatal("size", n)
		}
		// Finder pattern centres and the timing line.
		for _, c := range [][2]int{{3, 3}, {n - 4, 3}, {3, n - 4}} {
			if !m[c[1]][c[0]] || m[c[1]][c[0]+2] || !m[c[1]][c[0]+3] {
				t.Fatal("finder pattern missing", c)
			}
		}
		for i := 8; i < n-8; i++ {
			if m[6][i] != (i%2 == 0) || m[i][6] != (i%2 == 0) {
				t.Fatal("timing pattern broken at", i)
			}
		}
		if !m[n-8][8] {
			t.Fatal("dark module missing")
		}
	}
	if _, err := qrEncode(strings.Repeat("z", 214)); err == nil {
		t.Fatal("too long text must be refused")
	}
}

func TestReedSolomonKnownValue(t *testing.T) {
	// Well-known example: "HELLO WORLD" 1-M data codewords from the QR tutorial give these 10 EC bytes.
	data := []byte{32, 91, 11, 120, 209, 114, 220, 77, 67, 64, 236, 17, 236, 17, 236, 17}
	want := []byte{196, 35, 39, 119, 235, 215, 231, 226, 93, 23}
	got := rsRemainder(data, rsGenerator(10))
	if string(got) != string(want) {
		t.Fatal(got)
	}
}

// With QR_DUMP set, writes the matrices so an independent decoder can check them (see README of the tests).
func TestQRDump(t *testing.T) {
	dir := os.Getenv("QR_DUMP")
	if dir == "" {
		t.Skip("QR_DUMP not set")
	}
	for name, text := range map[string]string{
		"short": "http://192.168.1.20:8765/?k=Ab3dEf9hJkLm",
		"mid":   "http://10.0.0.5:8765/?k=Ab3dEf9hJkLm&x=" + strings.Repeat("q", 30),
		"long":  "http://172.16.254.200:65000/?k=" + strings.Repeat("Zz9", 30),
		"v10":   strings.Repeat("hello world ", 15),
	} {
		m, err := qrEncode(text)
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(dir+"/"+name+".txt", []byte(text+"\n"+strings.Join(qrRows(m), "\n")), 0o644); err != nil {
			t.Fatal(err)
		}
	}
}
