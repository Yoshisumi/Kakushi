package main

import (
	"encoding/base64"
	"errors"
	"regexp"
	"time"
)

// Keep each base64-encoded JSON-RPC call below the rpcd exec pipe limit.
// Only the final chunk enters the normal validation and atomic commit path.
const chunkLimit = 2048

var uploadID = regexp.MustCompile(`^[0-9a-f]{32}$`)

type uploadBuffer struct {
	id, session string
	deadline    time.Time
	data        []byte
}

func (u *uploadBuffer) expire(now time.Time) {
	if u.id != "" && !now.Before(u.deadline) {
		clear(u.data)
		*u = uploadBuffer{}
	}
}

func (u *uploadBuffer) append(q request, now time.Time) ([]byte, error) {
	u.expire(now)
	bad := errors.New("上传中断或数据无效，请重新导入")
	if !uploadID.MatchString(q.ID) || len(q.Data) > base64.StdEncoding.EncodedLen(chunkLimit) {
		return nil, bad
	}
	part, err := base64.StdEncoding.Strict().DecodeString(q.Data)
	if err != nil || len(part) == 0 || len(part) > chunkLimit {
		return nil, bad
	}
	if q.Offset == 0 && u.id != q.ID {
		if u.id != "" && u.session != q.Session {
			return nil, errors.New("另一个会话正在上传，请稍后重试")
		}
		clear(u.data)
		*u = uploadBuffer{id: q.ID, session: q.Session}
	}
	if q.ID != u.id || q.Session != u.session || q.Offset != len(u.data) || len(u.data)+len(part) > profileLimit {
		return nil, bad
	}
	u.data = append(u.data, part...)
	u.deadline = now.Add(45 * time.Second)
	if !q.Last {
		return nil, nil
	}
	raw := u.data
	*u = uploadBuffer{}
	return raw, nil
}
