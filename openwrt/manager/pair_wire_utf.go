package main

import (
	"encoding/binary"
	"errors"
	"io"
	"strings"
	"unicode/utf16"
	"unicode/utf8"
)

var errPairWireUTF = errors.New("配对字符串编码或长度无效")

func pairWireWrite(w io.Writer, b []byte) error {
	n, err := w.Write(b)
	if err == nil && n != len(b) {
		return io.ErrShortWrite
	}
	return err
}

// Java DataOutputStream.writeUTF counts encoded bytes in a big-endian
// unsigned short. NUL uses C0 80; supplementary runes use two UTF-16 units.
func pairWriteUTF(w io.Writer, s string) error {
	if len(s) > 65535 || !utf8.ValidString(s) {
		return errPairWireUTF
	}
	b := make([]byte, 2, len(s)+2)
	for _, unit := range utf16.Encode([]rune(s)) {
		switch {
		case unit > 0 && unit < 0x80:
			b = append(b, byte(unit))
		case unit < 0x800:
			b = append(b, 0xc0|byte(unit>>6), 0x80|byte(unit&63))
		default:
			b = append(b, 0xe0|byte(unit>>12), 0x80|byte(unit>>6&63), 0x80|byte(unit&63))
		}
		if len(b)-2 > 65535 {
			return errPairWireUTF
		}
	}
	binary.BigEndian.PutUint16(b, uint16(len(b)-2))
	return pairWireWrite(w, b)
}

func pairReadUTF(r io.Reader) (string, error) {
	var length uint16
	if err := binary.Read(r, binary.BigEndian, &length); err != nil {
		return "", err
	}
	b := make([]byte, length)
	if _, err := io.ReadFull(r, b); err != nil {
		return "", err
	}
	var out strings.Builder
	var high rune
	for len(b) != 0 {
		var unit rune
		switch {
		case b[0] > 0 && b[0] < 128:
			unit, b = rune(b[0]), b[1:]
		case b[0]&0xe0 == 0xc0 && len(b) >= 2 && b[1]&0xc0 == 0x80:
			unit = rune(b[0]&31)<<6 | rune(b[1]&63)
			if unit != 0 && unit < 128 {
				return "", errPairWireUTF
			}
			b = b[2:]
		case b[0]&0xf0 == 0xe0 && len(b) >= 3 && b[1]&0xc0 == 0x80 && b[2]&0xc0 == 0x80:
			unit = rune(b[0]&15)<<12 | rune(b[1]&63)<<6 | rune(b[2]&63)
			if unit < 0x800 {
				return "", errPairWireUTF
			}
			b = b[3:]
		default:
			return "", errPairWireUTF
		}
		switch {
		case high != 0:
			if unit < 0xdc00 || unit > 0xdfff {
				return "", errPairWireUTF
			}
			out.WriteRune(utf16.DecodeRune(high, unit))
			high = 0
		case unit >= 0xd800 && unit < 0xdc00:
			high = unit
		case utf16.IsSurrogate(unit):
			return "", errPairWireUTF
		default:
			out.WriteRune(unit)
		}
	}
	if high != 0 {
		return "", errPairWireUTF
	}
	return out.String(), nil
}
