package main

// Compartir en la TV: la pantalla de un computador o la cámara de un celular.
//
// La página abre el canal "emitir?<consulta>" y por ahí manda una segunda
// oferta WebRTC, solo de ida, con el video y el sonido. El navegador se encarga
// de bajar o subir la calidad según la red. Aquí se ordenan los paquetes, se
// arma cada cuadro y se le pasa a la app por su WebSocket local, que es la que
// decide si ese equipo tiene permiso (token o PIN) y la que lo muestra.
//
// Cada mensaje binario hacia la app: [tipo][clave][ms, 4 bytes][datos]
//   tipo 1 = H.264 (Annex B), 2 = VP8, 3 = Opus

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"log"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/pion/ice/v4"
	"github.com/pion/interceptor"
	"github.com/pion/rtcp"
	"github.com/pion/rtp"
	"github.com/pion/rtp/codecs"
	"github.com/pion/webrtc/v4"
)

const (
	emiH264 = 1
	emiVP8  = 2
	emiOpus = 3

	// Cuánto se espera un paquete perdido antes de seguir sin él.
	esperaVideo  = 150 * time.Millisecond
	esperaSonido = 60 * time.Millisecond
)

// ordenador entrega los paquetes en su orden; si uno no llega a tiempo, lo salta.
type ordenador struct {
	buf     map[uint16]*rtp.Packet
	next    uint16
	started bool
	hueco   time.Time
	espera  time.Duration
}

func nuevoOrdenador(espera time.Duration) *ordenador {
	return &ordenador{buf: map[uint16]*rtp.Packet{}, espera: espera}
}

func (o *ordenador) meter(p *rtp.Packet, now time.Time) (listos []*rtp.Packet, perdio bool) {
	if !o.started {
		o.started = true
		o.next = p.SequenceNumber
	}
	if int16(p.SequenceNumber-o.next) < 0 {
		return nil, false // repetido o demasiado tarde
	}
	o.buf[p.SequenceNumber] = p
	sacar := func() {
		for q, ok := o.buf[o.next]; ok; q, ok = o.buf[o.next] {
			delete(o.buf, o.next)
			listos = append(listos, q)
			o.next++
		}
	}
	sacar()
	if len(o.buf) == 0 {
		o.hueco = time.Time{}
		return listos, false
	}
	if len(listos) > 0 || o.hueco.IsZero() {
		o.hueco = now
		return listos, false
	}
	if now.Sub(o.hueco) < o.espera && len(o.buf) < 1024 {
		return listos, false
	}
	salto := uint16(0xffff)
	for s := range o.buf {
		salto = min(salto, s-o.next)
	}
	o.next += salto
	sacar()
	o.hueco = time.Time{}
	if len(o.buf) > 0 {
		o.hueco = now
	}
	return listos, true
}

// armador junta los paquetes de cada cuadro. Tras una pérdida no entrega nada
// hasta el próximo cuadro completo (clave), para no mostrar la imagen rota.
type armador struct {
	vp8    bool
	h264   codecs.H264Packet
	cur    []byte
	ts     uint32
	falta  bool // espera un cuadro clave
	saltar bool // el cuadro de marca ts quedó incompleto
}

func nuevoArmador(vp8 bool) *armador { return &armador{vp8: vp8, falta: true} }

// perdida: p es el primer paquete después del hueco.
func (a *armador) perdida(p *rtp.Packet) {
	a.h264 = codecs.H264Packet{}
	a.cur = nil
	a.falta = true
	a.saltar = true
	a.ts = p.Timestamp
}

func (a *armador) paquete(p *rtp.Packet) (cuadro []byte, clave bool) {
	if len(p.Payload) == 0 {
		return nil, false // relleno para medir la red
	}
	if p.Timestamp != a.ts {
		a.ts = p.Timestamp
		a.cur = nil
		a.saltar = false
	}
	if a.saltar {
		return nil, false
	}
	var d []byte
	var err error
	if a.vp8 {
		var v codecs.VP8Packet
		d, err = v.Unmarshal(p.Payload)
	} else {
		d, err = a.h264.Unmarshal(p.Payload)
	}
	if err != nil {
		return nil, false
	}
	a.cur = append(a.cur, d...)
	if !p.Marker || len(a.cur) == 0 {
		return nil, false
	}
	cuadro, a.cur = a.cur, nil
	clave = esClave(a.vp8, cuadro)
	if a.falta && !clave {
		return nil, false
	}
	a.falta = false
	return cuadro, clave
}

func esClave(vp8 bool, d []byte) bool {
	if vp8 {
		return d[0]&1 == 0
	}
	for i := 0; i+3 < len(d) && i < 1024; i++ {
		if d[i] == 0 && d[i+1] == 0 && d[i+2] == 1 && d[i+3]&31 == 5 {
			return true
		}
	}
	return false
}

func sobreCuadro(tipo byte, clave bool, ms uint32, d []byte) []byte {
	b := make([]byte, 6+len(d))
	b[0] = tipo
	if clave {
		b[1] = 1
	}
	binary.BigEndian.PutUint32(b[2:], ms)
	copy(b[6:], d)
	return b
}

func emisionAPI() (*webrtc.API, error) {
	m := &webrtc.MediaEngine{}
	fb := []webrtc.RTCPFeedback{{Type: "goog-remb"}, {Type: "ccm", Parameter: "fir"}, {Type: "nack"}, {Type: "nack", Parameter: "pli"}}
	video := func(mime, fmtp string, pt webrtc.PayloadType) error {
		return m.RegisterCodec(webrtc.RTPCodecParameters{PayloadType: pt, RTPCodecCapability: webrtc.RTPCodecCapability{
			MimeType: mime, ClockRate: 90000, SDPFmtpLine: fmtp, RTCPFeedback: fb}}, webrtc.RTPCodecTypeVideo)
	}
	const h = "level-asymmetry-allowed=1;packetization-mode=1;profile-level-id="
	for i, p := range []string{"42e01f", "42001f", "4d001f", "64001f"} {
		if err := video(webrtc.MimeTypeH264, h+p, webrtc.PayloadType(102+i)); err != nil {
			return nil, err
		}
	}
	if err := video(webrtc.MimeTypeVP8, "", 96); err != nil {
		return nil, err
	}
	if err := m.RegisterCodec(webrtc.RTPCodecParameters{PayloadType: 111, RTPCodecCapability: webrtc.RTPCodecCapability{
		MimeType: webrtc.MimeTypeOpus, ClockRate: 48000, Channels: 2, SDPFmtpLine: "minptime=10;useinbandfec=1"}}, webrtc.RTPCodecTypeAudio); err != nil {
		return nil, err
	}
	reg := &interceptor.Registry{}
	if err := webrtc.RegisterDefaultInterceptors(m, reg); err != nil {
		return nil, err
	}
	se := webrtc.SettingEngine{}
	se.SetICEMulticastDNSMode(ice.MulticastDNSModeDisabled)
	if n := p2pNet(); n != nil {
		se.SetNet(n)
	}
	return webrtc.NewAPI(webrtc.WithMediaEngine(m), webrtc.WithInterceptorRegistry(reg), webrtc.WithSettingEngine(se)), nil
}

type emision struct {
	s   *p2pServer
	ctx context.Context
	ws  *websocket.Conn

	mu     sync.Mutex
	pc     *webrtc.PeerConnection
	video  webrtc.SSRC
	ultPLI time.Time
	remota bool                      // ya se conoce la oferta
	rutas  []webrtc.ICECandidateInit // rutas del navegador que llegaron antes que ella
}

// ruta agrega un camino del navegador apenas lo descubre, sin esperar a tenerlos todos.
func (e *emision) ruta(c webrtc.ICECandidateInit) {
	e.mu.Lock()
	pc := e.pc
	if pc == nil || !e.remota {
		if len(e.rutas) < 50 {
			e.rutas = append(e.rutas, c)
		}
		e.mu.Unlock()
		return
	}
	e.mu.Unlock()
	pc.AddICECandidate(c)
}

func (e *emision) aLaApp(b []byte) { e.ws.Write(e.ctx, websocket.MessageBinary, b) }

// pedirClave le pide al navegador un cuadro completo (como mucho uno cada 300 ms).
func (e *emision) pedirClave() {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.pc == nil || e.video == 0 || time.Since(e.ultPLI) < 300*time.Millisecond {
		return
	}
	e.ultPLI = time.Now()
	e.pc.WriteRTCP([]rtcp.Packet{&rtcp.PictureLossIndication{MediaSSRC: uint32(e.video)}})
}

func (e *emision) cerrar() {
	e.mu.Lock()
	pc := e.pc
	e.pc, e.remota = nil, false
	e.mu.Unlock()
	if pc != nil {
		pc.Close()
	}
}

func (e *emision) contestar(oferta string, alCaer func(), nueva func(webrtc.ICECandidateInit)) (string, error) {
	api, err := emisionAPI()
	if err != nil {
		return "", err
	}
	pc, err := api.NewPeerConnection(webrtc.Configuration{ICEServers: []webrtc.ICEServer{{URLs: e.s.stun}}})
	if err != nil {
		return "", err
	}
	e.cerrar() // una oferta nueva reemplaza a la anterior
	e.mu.Lock()
	e.pc = pc
	e.mu.Unlock()
	pc.OnICECandidate(func(c *webrtc.ICECandidate) {
		if c != nil {
			nueva(c.ToJSON())
		}
	})
	pc.OnConnectionStateChange(func(st webrtc.PeerConnectionState) {
		log.Printf("emisión: %s", st)
		if st == webrtc.PeerConnectionStateFailed {
			alCaer()
		}
	})
	pc.OnTrack(func(t *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		log.Printf("emisión: %s", t.Codec().MimeType)
		if t.Kind() == webrtc.RTPCodecTypeAudio {
			e.sonido(t)
			return
		}
		e.mu.Lock()
		e.video = t.SSRC()
		e.mu.Unlock()
		e.imagen(t)
	})
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: oferta}); err != nil {
		return "", err
	}
	e.mu.Lock()
	rutas := e.rutas
	e.rutas, e.remota = nil, true
	e.mu.Unlock()
	for _, c := range rutas {
		pc.AddICECandidate(c)
	}
	ans, err := pc.CreateAnswer(nil)
	if err != nil {
		return "", err
	}
	if err := pc.SetLocalDescription(ans); err != nil {
		return "", err
	}
	return ans.SDP, nil
}

func (e *emision) imagen(t *webrtc.TrackRemote) {
	vp8 := strings.EqualFold(t.Codec().MimeType, webrtc.MimeTypeVP8)
	tipo := byte(emiH264)
	if vp8 {
		tipo = emiVP8
	}
	orden, arma := nuevoOrdenador(esperaVideo), nuevoArmador(vp8)
	var base uint32
	primero := true
	for {
		p, _, err := t.ReadRTP()
		if err != nil {
			return
		}
		listos, perdio := orden.meter(p, time.Now())
		if perdio && len(listos) > 0 {
			arma.perdida(listos[0])
			e.pedirClave()
		}
		for _, q := range listos {
			d, clave := arma.paquete(q)
			if d == nil {
				if arma.falta && q.Marker {
					e.pedirClave()
				}
				continue
			}
			if primero {
				base, primero = q.Timestamp, false
			}
			e.aLaApp(sobreCuadro(tipo, clave, (q.Timestamp-base)/90, d))
		}
	}
}

func (e *emision) sonido(t *webrtc.TrackRemote) {
	orden := nuevoOrdenador(esperaSonido)
	var base uint32
	primero := true
	for {
		p, _, err := t.ReadRTP()
		if err != nil {
			return
		}
		listos, _ := orden.meter(p, time.Now())
		for _, q := range listos {
			if len(q.Payload) == 0 {
				continue
			}
			if primero {
				base, primero = q.Timestamp, false
			}
			e.aLaApp(sobreCuadro(emiOpus, true, (q.Timestamp-base)/48, q.Payload))
		}
	}
}

// serveEmision atiende el canal "emitir?<consulta>".
func (s *p2pServer) serveEmision(ctx context.Context, dc *webrtc.DataChannel, v *visita, query string) {
	dc.OnOpen(func() {
		wctx, cancel := context.WithCancel(ctx)
		// La app comprueba el permiso: sin token válido no se abre y aquí termina todo.
		ws, _, err := websocket.Dial(wctx, "ws://"+s.target+"/ws?"+query, &websocket.DialOptions{HTTPHeader: s.headers(v)})
		if err != nil {
			log.Printf("emisión, ws local: %v", err)
			cancel()
			dc.Close()
			return
		}
		ws.SetReadLimit(1 << 20)
		e := &emision{s: s, ctx: wctx, ws: ws}
		fin := func() {
			cancel()
			e.cerrar()
			ws.Close(websocket.StatusNormalClosure, "")
			dc.Close()
		}
		dc.OnClose(func() { go fin() })
		dc.OnMessage(func(m webrtc.DataChannelMessage) {
			if !m.IsString {
				return
			}
			var o struct {
				T   string                  `json:"t"`
				SDP string                  `json:"sdp"`
				C   webrtc.ICECandidateInit `json:"c"`
			}
			if json.Unmarshal(m.Data, &o) != nil {
				return
			}
			if o.T == "ruta" {
				e.ruta(o.C)
				return
			}
			if o.T != "oferta" {
				ws.Write(wctx, websocket.MessageText, m.Data)
				return
			}
			go func() {
				r := map[string]string{"t": "respuesta"}
				sdp, err := e.contestar(o.SDP, func() { go fin() }, func(c webrtc.ICECandidateInit) {
					b, _ := json.Marshal(map[string]any{"t": "ruta", "c": c})
					dc.SendText(string(b))
				})
				if err != nil {
					log.Printf("emisión: %v", err)
					r = map[string]string{"t": "fin", "msg": "La TV no pudo recibir el video de este navegador."}
				} else {
					r["sdp"] = sdp
				}
				b, _ := json.Marshal(r)
				dc.SendText(string(b))
			}()
		})
		go func() {
			defer fin()
			for {
				typ, data, err := ws.Read(wctx)
				if err != nil {
					return
				}
				if typ != websocket.MessageText {
					continue
				}
				if string(data) == `{"t":"clave"}` {
					e.pedirClave()
					continue
				}
				if dc.SendText(string(data)) != nil {
					return
				}
			}
		}()
	})
}
