package main

// Cliente MQTT 3.1.1 mínimo sobre WebSocket: solo lo que hace falta para la
// señalización (conectar, suscribirse, publicar con QoS 0 y mantener viva la
// conexión). Así no se agrega otra dependencia.

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
)

type mqttMsg struct {
	Topic   string
	Payload []byte
}

type mqttClient struct {
	ws     *websocket.Conn
	ctx    context.Context
	cancel context.CancelFunc
	wmu    sync.Mutex
	msgs   chan mqttMsg
	pid    uint16
	rx     atomic.Int64 // última vez que el servidor dijo algo (Unix ms)
	buf    []byte
}

const mqttKeepAlive = 30 * time.Second

func mqttDial(ctx context.Context, url string) (*mqttClient, error) {
	dctx, dcancel := context.WithTimeout(ctx, 15*time.Second)
	defer dcancel()
	ws, _, err := websocket.Dial(dctx, url, &websocket.DialOptions{Subprotocols: []string{"mqtt"}})
	if err != nil {
		return nil, err
	}
	ws.SetReadLimit(1 << 20)
	cctx, cancel := context.WithCancel(ctx)
	c := &mqttClient{ws: ws, ctx: cctx, cancel: cancel, msgs: make(chan mqttMsg, 32)}

	id := make([]byte, 8)
	rand.Read(id)
	clientID := "tvespejo-" + hex.EncodeToString(id)
	var vh []byte
	vh = append(vh, mqttStr("MQTT")...)
	vh = append(vh, 4, 0x02) // nivel 4 (3.1.1), sesión limpia
	vh = binary.BigEndian.AppendUint16(vh, uint16(mqttKeepAlive/time.Second))
	vh = append(vh, mqttStr(clientID)...)
	if err := c.write(0x10, vh); err != nil {
		c.Close()
		return nil, err
	}
	typ, body, err := c.read(dctx)
	if err != nil {
		c.Close()
		return nil, err
	}
	if typ != 0x20 || len(body) < 2 || body[1] != 0 {
		c.Close()
		return nil, fmt.Errorf("el servidor rechazó la conexión MQTT")
	}
	c.rx.Store(time.Now().UnixMilli())
	go c.readLoop()
	go c.pingLoop()
	return c, nil
}

func mqttStr(s string) []byte {
	b := binary.BigEndian.AppendUint16(nil, uint16(len(s)))
	return append(b, s...)
}

func mqttLen(n int) []byte {
	var b []byte
	for {
		d := byte(n % 128)
		n /= 128
		if n > 0 {
			d |= 0x80
		}
		b = append(b, d)
		if n == 0 {
			return b
		}
	}
}

func (c *mqttClient) write(header byte, body []byte) error {
	pkt := append([]byte{header}, mqttLen(len(body))...)
	pkt = append(pkt, body...)
	c.wmu.Lock()
	defer c.wmu.Unlock()
	wctx, cancel := context.WithTimeout(c.ctx, 10*time.Second)
	defer cancel()
	return c.ws.Write(wctx, websocket.MessageBinary, pkt)
}

// read devuelve un paquete completo. Los paquetes pueden llegar partidos en
// varios mensajes WebSocket o varios en uno: se juntan en buf.
func (c *mqttClient) read(ctx context.Context) (byte, []byte, error) {
	for {
		if len(c.buf) >= 2 {
			n, mult, i, ok := 0, 1, 1, false
			for ; i < len(c.buf) && i <= 4; i++ {
				n += int(c.buf[i]&0x7f) * mult
				mult *= 128
				if c.buf[i]&0x80 == 0 {
					i++
					ok = true
					break
				}
			}
			if !ok && i > 4 {
				return 0, nil, io.ErrUnexpectedEOF
			}
			if ok && i+n <= len(c.buf) {
				typ := c.buf[0]
				body := append([]byte(nil), c.buf[i:i+n]...)
				c.buf = c.buf[i+n:]
				return typ, body, nil
			}
		}
		_, data, err := c.ws.Read(ctx)
		if err != nil {
			return 0, nil, err
		}
		c.buf = append(c.buf, data...)
	}
}

func (c *mqttClient) readLoop() {
	defer c.Close()
	defer close(c.msgs)
	for {
		typ, body, err := c.read(c.ctx)
		if err != nil {
			return
		}
		c.rx.Store(time.Now().UnixMilli())
		if typ&0xf0 != 0x30 || len(body) < 2 { // solo interesa PUBLISH
			continue
		}
		tl := int(binary.BigEndian.Uint16(body))
		if 2+tl > len(body) {
			continue
		}
		topic := string(body[2 : 2+tl])
		rest := body[2+tl:]
		if (typ>>1)&3 > 0 { // QoS > 0: se salta el identificador
			if len(rest) < 2 {
				continue
			}
			rest = rest[2:]
		}
		select {
		case c.msgs <- mqttMsg{Topic: topic, Payload: append([]byte(nil), rest...)}:
		default: // si nadie lee, se descarta
		}
	}
}

func (c *mqttClient) pingLoop() {
	t := time.NewTicker(mqttKeepAlive / 2)
	defer t.Stop()
	for {
		select {
		case <-c.ctx.Done():
			return
		case <-t.C:
			// Sin respuesta a varios pings: la conexión murió sin avisar (pasa tras el reposo).
			if time.Now().UnixMilli()-c.rx.Load() > int64(3*mqttKeepAlive/2/time.Millisecond) {
				c.Close()
				return
			}
			if err := c.write(0xc0, nil); err != nil {
				c.Close()
				return
			}
		}
	}
}

func (c *mqttClient) Subscribe(topic string) error {
	c.pid++
	body := binary.BigEndian.AppendUint16(nil, c.pid)
	body = append(body, mqttStr(topic)...)
	body = append(body, 0) // QoS 0
	return c.write(0x82, body)
}

func (c *mqttClient) Publish(topic string, payload []byte, retain bool) error {
	h := byte(0x30)
	if retain {
		h |= 1
	}
	body := append(mqttStr(topic), payload...)
	return c.write(h, body)
}

func (c *mqttClient) Messages() <-chan mqttMsg { return c.msgs }

func (c *mqttClient) Done() <-chan struct{} { return c.ctx.Done() }

func (c *mqttClient) Close() {
	c.cancel()
	c.ws.Close(websocket.StatusNormalClosure, "")
}
