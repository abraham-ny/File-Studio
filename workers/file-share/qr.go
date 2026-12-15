package main

import (
	"errors"
	"strings"
)

// A small QR Code encoder: byte mode, error correction level M, versions 1 to 10 (up to 213 bytes).
// That is plenty for a local address, and it needs no dependency.

// Per version: total codewords, error-correction codewords per block, number of blocks (level M).
var qrVersions = [11][3]int{
	{}, {26, 10, 1}, {44, 16, 1}, {70, 26, 1}, {100, 18, 2}, {134, 24, 2}, {172, 16, 4},
	{196, 18, 4}, {242, 22, 4}, {292, 22, 5}, {346, 26, 5},
}

var qrAlignment = [11][]int{
	{}, {}, {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34}, {6, 22, 38}, {6, 24, 42}, {6, 26, 46}, {6, 28, 50},
}

func qrDataCodewords(v int) int {
	return qrVersions[v][0] - qrVersions[v][1]*qrVersions[v][2]
}

// qrEncode returns the module matrix (true = dark) for the text.
func qrEncode(text string) ([][]bool, error) {
	data := []byte(text)
	version := 0
	for v := 1; v <= 10; v++ {
		countBits := 8
		if v >= 10 {
			countBits = 16
		}
		if 4+countBits+8*len(data) <= 8*qrDataCodewords(v) {
			version = v
			break
		}
	}
	if version == 0 {
		return nil, errors.New("the address is too long for a QR code")
	}
	var bits []bool
	put := func(value, n int) {
		for i := n - 1; i >= 0; i-- {
			bits = append(bits, value>>uint(i)&1 == 1)
		}
	}
	put(0b0100, 4)
	if version >= 10 {
		put(len(data), 16)
	} else {
		put(len(data), 8)
	}
	for _, b := range data {
		put(int(b), 8)
	}
	capacity := 8 * qrDataCodewords(version)
	for t := 0; t < 4 && len(bits) < capacity; t++ {
		bits = append(bits, false)
	}
	for len(bits)%8 != 0 {
		bits = append(bits, false)
	}
	codewords := make([]byte, 0, qrDataCodewords(version))
	for i := 0; i < len(bits); i += 8 {
		var b byte
		for j := 0; j < 8; j++ {
			b <<= 1
			if bits[i+j] {
				b |= 1
			}
		}
		codewords = append(codewords, b)
	}
	for pad := byte(0xEC); len(codewords) < qrDataCodewords(version); pad ^= 0xEC ^ 0x11 {
		codewords = append(codewords, pad)
	}
	all := qrInterleave(codewords, version)

	size := 17 + 4*version
	q := &qrMatrix{size: size, version: version}
	q.modules = make([][]bool, size)
	q.fixed = make([][]bool, size)
	for i := range q.modules {
		q.modules[i] = make([]bool, size)
		q.fixed[i] = make([]bool, size)
	}
	q.drawFunctionPatterns()
	q.placeData(all)
	best, bestScore := 0, int(^uint(0)>>1)
	for mask := 0; mask < 8; mask++ {
		q.applyMask(mask)
		q.drawFormat(mask)
		if score := q.penalty(); score < bestScore {
			best, bestScore = mask, score
		}
		q.applyMask(mask) // masks undo themselves
	}
	q.applyMask(best)
	q.drawFormat(best)
	return q.modules, nil
}

func qrInterleave(data []byte, version int) []byte {
	total, ecLen, blocks := qrVersions[version][0], qrVersions[version][1], qrVersions[version][2]
	dataTotal := total - ecLen*blocks
	short := dataTotal / blocks
	extra := dataTotal % blocks // the last "extra" blocks have one more data byte
	generator := rsGenerator(ecLen)
	var dataBlocks, ecBlocks [][]byte
	pos := 0
	for i := 0; i < blocks; i++ {
		n := short
		if i >= blocks-extra {
			n++
		}
		block := data[pos : pos+n]
		pos += n
		dataBlocks = append(dataBlocks, block)
		ecBlocks = append(ecBlocks, rsRemainder(block, generator))
	}
	var out []byte
	for i := 0; i <= short; i++ {
		for _, b := range dataBlocks {
			if i < len(b) {
				out = append(out, b[i])
			}
		}
	}
	for i := 0; i < ecLen; i++ {
		for _, b := range ecBlocks {
			out = append(out, b[i])
		}
	}
	return out
}

// Reed-Solomon over GF(256) with the QR polynomial 0x11D.
func gfMul(a, b byte) byte {
	var r int
	x, y := int(a), int(b)
	for y > 0 {
		if y&1 == 1 {
			r ^= x
		}
		x <<= 1
		if x&0x100 != 0 {
			x ^= 0x11D
		}
		y >>= 1
	}
	return byte(r)
}

func rsGenerator(degree int) []byte {
	g := make([]byte, degree)
	g[degree-1] = 1
	root := byte(1)
	for i := 0; i < degree; i++ {
		for j := 0; j < degree; j++ {
			g[j] = gfMul(g[j], root)
			if j+1 < degree {
				g[j] ^= g[j+1]
			}
		}
		root = gfMul(root, 2)
	}
	return g
}

func rsRemainder(data, generator []byte) []byte {
	result := make([]byte, len(generator))
	for _, b := range data {
		factor := b ^ result[0]
		copy(result, result[1:])
		result[len(result)-1] = 0
		for i, g := range generator {
			result[i] ^= gfMul(g, factor)
		}
	}
	return result
}

type qrMatrix struct {
	size, version int
	modules       [][]bool
	fixed         [][]bool
}

func (q *qrMatrix) set(x, y int, dark bool) {
	q.modules[y][x] = dark
	q.fixed[y][x] = true
}

func (q *qrMatrix) drawFunctionPatterns() {
	for i := 0; i < q.size; i++ {
		q.set(6, i, i%2 == 0)
		q.set(i, 6, i%2 == 0)
	}
	finder := func(cx, cy int) {
		for dy := -4; dy <= 4; dy++ {
			for dx := -4; dx <= 4; dx++ {
				x, y := cx+dx, cy+dy
				if x < 0 || y < 0 || x >= q.size || y >= q.size {
					continue
				}
				d := max(abs(dx), abs(dy))
				q.set(x, y, d != 2 && d != 4)
			}
		}
	}
	finder(3, 3)
	finder(q.size-4, 3)
	finder(3, q.size-4)
	pos := qrAlignment[q.version]
	for i, cy := range pos {
		for j, cx := range pos {
			if (i == 0 && j == 0) || (i == 0 && j == len(pos)-1) || (i == len(pos)-1 && j == 0) {
				continue
			}
			for dy := -2; dy <= 2; dy++ {
				for dx := -2; dx <= 2; dx++ {
					q.set(cx+dx, cy+dy, max(abs(dx), abs(dy)) != 1)
				}
			}
		}
	}
	q.drawFormat(0) // reserves the format areas
	if q.version >= 7 {
		rem := q.version
		for i := 0; i < 12; i++ {
			rem = rem<<1 ^ (rem>>11)*0x1F25
		}
		bits := q.version<<12 | rem
		for i := 0; i < 18; i++ {
			dark := bits>>uint(i)&1 == 1
			a, b := q.size-11+i%3, i/3
			q.set(a, b, dark)
			q.set(b, a, dark)
		}
	}
}

func (q *qrMatrix) drawFormat(mask int) {
	data := 0<<3 | mask // error correction level M is 00
	rem := data
	for i := 0; i < 10; i++ {
		rem = rem<<1 ^ (rem>>9)*0x537
	}
	bits := (data<<10 | rem) ^ 0x5412
	bit := func(i int) bool { return bits>>uint(i)&1 == 1 }
	for i := 0; i <= 5; i++ {
		q.set(8, i, bit(i))
	}
	q.set(8, 7, bit(6))
	q.set(8, 8, bit(7))
	q.set(7, 8, bit(8))
	for i := 9; i < 15; i++ {
		q.set(14-i, 8, bit(i))
	}
	for i := 0; i < 8; i++ {
		q.set(q.size-1-i, 8, bit(i))
	}
	for i := 8; i < 15; i++ {
		q.set(8, q.size-15+i, bit(i))
	}
	q.set(8, q.size-8, true)
}

func (q *qrMatrix) placeData(data []byte) {
	i := 0
	for right := q.size - 1; right >= 1; right -= 2 {
		if right == 6 {
			right = 5
		}
		for vert := 0; vert < q.size; vert++ {
			for j := 0; j < 2; j++ {
				x := right - j
				y := vert
				if (right+1)&2 == 0 {
					y = q.size - 1 - vert
				}
				if !q.fixed[y][x] && i < len(data)*8 {
					q.modules[y][x] = data[i>>3]>>uint(7-i&7)&1 == 1
					i++
				}
			}
		}
	}
}

func (q *qrMatrix) applyMask(mask int) {
	for y := 0; y < q.size; y++ {
		for x := 0; x < q.size; x++ {
			var invert bool
			switch mask {
			case 0:
				invert = (x+y)%2 == 0
			case 1:
				invert = y%2 == 0
			case 2:
				invert = x%3 == 0
			case 3:
				invert = (x+y)%3 == 0
			case 4:
				invert = (x/3+y/2)%2 == 0
			case 5:
				invert = x*y%2+x*y%3 == 0
			case 6:
				invert = (x*y%2+x*y%3)%2 == 0
			default:
				invert = ((x+y)%2+x*y%3)%2 == 0
			}
			if invert && !q.fixed[y][x] {
				q.modules[y][x] = !q.modules[y][x]
			}
		}
	}
}

// penalty scores a mask choice (lower is better). Any mask yields a valid code; this only picks a readable one.
func (q *qrMatrix) penalty() int {
	score := 0
	line := func(get func(i int) bool) {
		run := 1
		for i := 1; i < q.size; i++ {
			if get(i) == get(i-1) {
				run++
				continue
			}
			if run >= 5 {
				score += 3 + run - 5
			}
			run = 1
		}
		if run >= 5 {
			score += 3 + run - 5
		}
	}
	for a := 0; a < q.size; a++ {
		a := a
		line(func(i int) bool { return q.modules[a][i] })
		line(func(i int) bool { return q.modules[i][a] })
	}
	for y := 0; y+1 < q.size; y++ {
		for x := 0; x+1 < q.size; x++ {
			c := q.modules[y][x]
			if c == q.modules[y][x+1] && c == q.modules[y+1][x] && c == q.modules[y+1][x+1] {
				score += 3
			}
		}
	}
	dark := 0
	for _, row := range q.modules {
		for _, c := range row {
			if c {
				dark++
			}
		}
	}
	total := q.size * q.size
	score += abs(dark*20-total*10) / total * 10
	return score
}

func abs(a int) int {
	if a < 0 {
		return -a
	}
	return a
}

// qrRows turns the matrix into rows of "0" and "1" for the JSON message.
func qrRows(m [][]bool) []string {
	rows := make([]string, len(m))
	for y, row := range m {
		var b strings.Builder
		for _, c := range row {
			if c {
				b.WriteByte('1')
			} else {
				b.WriteByte('0')
			}
		}
		rows[y] = b.String()
	}
	return rows
}
