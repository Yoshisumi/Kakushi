//go:build cgo && (android || hostjni)

package main

/*
#cgo LDFLAGS: -ldl
#include <stddef.h>
int check_converted(const void *data, size_t size, size_t additions, int kakusu);
*/
import "C"
import "unsafe"

func init() {
	// Present on every JNI build, including host integration tests. No
	// configuration bytes are copied to Java or a second staging file.
	checkConverted = func(data []byte, additions int, kakusu bool) int {
		var useKakusu C.int
		if kakusu {
			useKakusu = 1
		}
		return int(C.check_converted(unsafe.Pointer(unsafe.SliceData(data)), C.size_t(len(data)), C.size_t(additions), useKakusu))
	}
}

//export profileExchange
func profileExchange(data unsafe.Pointer, size C.int) *C.char {
	if data == nil || size <= 0 || size > 4<<20 {
		return C.CString(`{"error":"request"}`)
	}
	return C.CString(exchangeJSON(C.GoBytes(data, size)))
}
