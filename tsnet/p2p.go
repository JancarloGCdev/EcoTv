package main

// Acceso con ID y contraseña, sin cuentas (modo "p2p"), parecido a RustDesk.
//
// La TV y el celular se encuentran en un servidor MQTT público (solo para
// presentarse) y luego se conectan directo con WebRTC. Por el canal de datos
// viaja lo mismo que por la red de casa: las peticiones a la página y el
// WebSocket del video, el sonido y el control.
//
// Seguridad:
//   - La TV tiene un par de claves propio (P-256) y publica la pública.
//   - El celular cifra su oferta con AES-GCM usando una clave que sale de
//     ECDH(efímera del celular, clave de la TV) + K, donde
//     K = PBKDF2-SHA256(contraseña, "tvespejo-p2p:"+ID, 100000).
//     Quien solo mire el servidor público no puede ni intentar adivinar la
//     contraseña sin conexión: le falta la clave privada de la TV.
//     En vez de K también vale el secreto del código QR de la pantalla (una
//     sola vez) o el de un equipo recordado: ver llaves.go.
//   - La respuesta va cifrada igual; dentro viajan las huellas DTLS, así que
//     nadie puede meterse en medio sin saber la contraseña.
//   - Muchos intentos fallidos seguidos bloquean el acceso un rato.
//
// Uso: tvespejo_tsnet p2p -dir <carpeta> -id <ID> [-target 127.0.0.1:8080]
// Variables: TVESPEJO_P2P_KEY (K en hexadecimal; vacía si no hay perfil), TVESPEJO_BRIDGE (secreto
// compartido con el servidor de la TV).

import (
	"bufio"
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/pion/ice/v4"
	"github.com/pion/webrtc/v4"
)

// Servidores públicos de encuentro (la página usa la misma lista).
var defaultBrokers = []string{
	"wss://broker.emqx.io:8084/mqtt",
	"wss://broker.hivemq.com:8884/mqtt",
}

var defaultSTUN = []string{
	"stun:stun.l.google.com:19302",
	"stun:stun.cloudflare.com:3478",
}

const (
	maxPeers   = 3
	chunkSize  = 16000
	maxFails   = 10
	failWindow = time.Minute
	lockTime   = 2 * time.Minute
	maxLock    = time.Hour
	// Tras 1 hora sin fallos se olvida la escalada.
	forgetFails = time.Hour
)

var b64 = base64.RawURLEncoding

type p2pEstado struct {
	State   string `json:"state"` // starting | online | error
	Key     string `json:"key,omitempty"`
	Brokers int    `json:"brokers"`
	Peers   int    `json:"peers"`
	Msg     string `json:"msg,omitempty"`
}

type p2pServer struct {
	id      string
	topic   string
	k       []byte   // K derivada de la contraseña (nil si no hay perfil)
	qrs     []llave  // códigos QR vigentes
	equipos [][]byte // llaves de los equipos recordados que entraron con el QR
	priv    *ecdh.PrivateKey
	pubB64  string
	target  string
	secret  string
	stun    []string
	brokers []string

	mu        sync.Mutex
	online    map[string]bool
	peers     int
	seen      map[string]time.Time
	fails     []time.Time
	lockUntil time.Time
	rounds    int
	lastFail  time.Time

	screenOn bool                 // la TV está encendida (no en reposo)
	offSince time.Time            // desde cuándo está en reposo
	clients  map[*mqttClient]bool // conexiones vivas con los servidores de encuentro
	wake     chan struct{}        // se cierra al encender: reintenta ya
}

func runP2P(args []string) {
	fs := flag.NewFlagSet("p2p", flag.ExitOnError)
	dir := fs.String("dir", "", "carpeta para la clave de la TV")
	id := fs.String("id", "", "ID de la TV (9 cifras)")
	target := fs.String("target", "127.0.0.1:8080", "servidor local de la TV")
	brokers := fs.String("brokers", strings.Join(defaultBrokers, ","), "servidores MQTT (wss://…)")
	stun := fs.String("stun", strings.Join(defaultSTUN, ","), "servidores STUN")
	fs.Parse(args)
	log.SetFlags(log.Ltime)
	log.SetPrefix("p2p: ")

	k := llaveDe(os.Getenv("TVESPEJO_P2P_KEY"))
	if *dir == "" || *id == "" {
		log.Fatal("faltan -dir o -id")
	}
	priv, err := cargarClave(filepath.Join(*dir, "p2p.key"))
	if err != nil {
		log.Fatalf("clave: %v", err)
	}
	s := &p2pServer{
		id:      *id,
		topic:   topicFor(*id),
		k:       k,
		priv:    priv,
		pubB64:  b64.EncodeToString(priv.PublicKey().Bytes()),
		target:  *target,
		secret:  os.Getenv("TVESPEJO_BRIDGE"),
		stun:    splitList(*stun),
		brokers: splitList(*brokers),
		online:  map[string]bool{},
		seen:    map[string]time.Time{},

		screenOn: true,
		clients:  map[*mqttClient]bool{},
		wake:     make(chan struct{}),
	}
	ctx, cancel := context.WithCancel(context.Background())
	go func() {
		// stdin: "screen on|off" = la TV se encendió o se apagó;
		// "quit" o fin de la entrada = salir.
		// Lo demás son llaves (ver orden).
		sc := bufio.NewScanner(os.Stdin)
	leer:
		for sc.Scan() {
			switch strings.TrimSpace(sc.Text()) {
			case "quit":
				break leer
			case "screen on":
				s.setScreen(true)
			case "screen off":
				s.setScreen(false)
			default:
				s.orden(sc.Text())
			}
		}
		cancel()
		os.Exit(0)
	}()
	s.report()
	for _, b := range s.brokers {
		go s.brokerLoop(ctx, b)
	}
	<-ctx.Done()
}

func splitList(s string) []string {
	var out []string
	for _, x := range strings.Split(s, ",") {
		if x = strings.TrimSpace(x); x != "" {
			out = append(out, x)
		}
	}
	return out
}

// topicFor no usa el ID tal cual, para no exponerlo en el servidor público.
func topicFor(id string) string {
	h := sha256.Sum256([]byte("tvespejo:" + id))
	return "tvespejo/v1/" + hex.EncodeToString(h[:12])
}

func cargarClave(path string) (*ecdh.PrivateKey, error) {
	if b, err := os.ReadFile(path); err == nil {
		if k, err := ecdh.P256().NewPrivateKey(b); err == nil {
			return k, nil
		}
	}
	k, err := ecdh.P256().GenerateKey(rand.Reader)
	if err != nil {
		return nil, err
	}
	if err := os.WriteFile(path, k.Bytes(), 0o600); err != nil {
		return nil, err
	}
	return k, nil
}

func (s *p2pServer) report() {
	s.mu.Lock()
	n := 0
	for _, ok := range s.online {
		if ok {
			n++
		}
	}
	e := p2pEstado{State: "starting", Key: s.pubB64, Brokers: n, Peers: s.peers}
	s.mu.Unlock()
	if n > 0 {
		e.State = "online"
	} else {
		e.Msg = "Conectando con el servidor de encuentro…"
	}
	b, _ := json.Marshal(e)
	outMu.Lock()
	defer outMu.Unlock()
	if string(b) != ultimo {
		ultimo = string(b)
		fmt.Fprintln(os.Stdout, string(b))
	}
}

func (s *p2pServer) setOnline(broker string, on bool) {
	s.mu.Lock()
	s.online[broker] = on
	s.mu.Unlock()
	s.report()
}

// keyMsg: la clave pública de la TV y si está encendida.
func (s *p2pServer) keyMsg() []byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	b, _ := json.Marshal(map[string]any{"v": 1, "k": s.pubB64, "on": s.screenOn})
	return b
}

// setScreen publica el cambio para los celulares que estén esperando. Queda
// guardado (retenido) en el servidor: así también lo sabe quien abra la página
// después, cuando la TV ya apagó el wifi.
func (s *p2pServer) setScreen(on bool) {
	s.mu.Lock()
	if s.screenOn == on {
		s.mu.Unlock()
		return
	}
	s.screenOn = on
	dormida := on && time.Since(s.offSince) > 30*time.Second
	if !on {
		s.offSince = time.Now()
	}
	var cs []*mqttClient
	for c := range s.clients {
		cs = append(cs, c)
	}
	if on {
		close(s.wake)
		s.wake = make(chan struct{})
	}
	s.mu.Unlock()
	log.Printf("pantalla encendida: %v", on)
	key := s.keyMsg()
	for _, c := range cs {
		go func() {
			c.Publish(s.topic+"/key", key, true)
			// Tras un rato en reposo la conexión puede estar muerta sin saberlo: se rehace.
			if dormida {
				c.Close()
			}
		}()
	}
}

// brokerLoop se mantiene conectado a un servidor de encuentro y atiende ofertas.
func (s *p2pServer) brokerLoop(ctx context.Context, url string) {
	wait := 2 * time.Second
	for ctx.Err() == nil {
		c, err := mqttDial(ctx, url)
		if err != nil {
			log.Printf("%s: %v", url, err)
		} else {
			wait = 2 * time.Second
			ok := c.Subscribe(s.topic+"/tv") == nil
			// Algunos servidores publicos no guardan mensajes retenidos: el
			// celular tambien puede pedir la clave publicando en /q.
			ok = ok && c.Subscribe(s.topic+"/q") == nil
			s.mu.Lock()
			s.clients[c] = true
			s.mu.Unlock()
			ok = ok && c.Publish(s.topic+"/key", s.keyMsg(), true) == nil
			if ok {
				log.Printf("en línea en %s", url)
				s.setOnline(url, true)
				for m := range c.Messages() {
					if m.Topic == s.topic+"/q" {
						c.Publish(s.topic+"/key", s.keyMsg(), false)
						continue
					}
					go s.handleOffer(ctx, c, m.Payload)
				}
			}
			c.Close()
			s.mu.Lock()
			delete(s.clients, c)
			s.mu.Unlock()
			s.setOnline(url, false)
		}
		s.mu.Lock()
		wake := s.wake
		s.mu.Unlock()
		select {
		case <-ctx.Done():
			return
		case <-time.After(wait):
		case <-wake:
			wait = time.Second
		}
		if wait < time.Minute {
			wait *= 2
		}
	}
}

type sobre struct {
	V   int    `json:"v"`
	S   string `json:"s,omitempty"`
	E   string `json:"e,omitempty"`
	N   string `json:"n,omitempty"`
	C   string `json:"c,omitempty"`
	Err string `json:"err,omitempty"`
}

type contenido struct {
	SDP string `json:"sdp"`
	TS  int64  `json:"ts,omitempty"`
	S   string `json:"s"`
}

func (s *p2pServer) compartido(eph []byte) ([]byte, error) {
	pub, err := ecdh.P256().NewPublicKey(eph)
	if err != nil {
		return nil, err
	}
	return s.priv.ECDH(pub)
}

func mezclar(shared, k, eph []byte) []byte {
	h := sha256.New()
	h.Write(shared)
	h.Write(k)
	h.Write(eph)
	return h.Sum(nil)
}

func sellar(key, plain []byte) (nonce, ct []byte, err error) {
	blk, err := aes.NewCipher(key)
	if err != nil {
		return nil, nil, err
	}
	g, err := cipher.NewGCM(blk)
	if err != nil {
		return nil, nil, err
	}
	nonce = make([]byte, g.NonceSize())
	rand.Read(nonce)
	return nonce, g.Seal(nil, nonce, plain, nil), nil
}

func abrir(key, nonce, ct []byte) ([]byte, error) {
	blk, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	g, err := cipher.NewGCM(blk)
	if err != nil {
		return nil, err
	}
	if len(nonce) != g.NonceSize() {
		return nil, errors.New("nonce")
	}
	return g.Open(nil, nonce, ct, nil)
}

func validSession(sid string) bool {
	if len(sid) < 8 || len(sid) > 40 {
		return false
	}
	for _, r := range sid {
		if !(r >= '0' && r <= '9' || r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z') {
			return false
		}
	}
	return true
}

func (s *p2pServer) handleOffer(ctx context.Context, c *mqttClient, payload []byte) {
	var env sobre
	if json.Unmarshal(payload, &env) != nil || env.V != 1 || !validSession(env.S) {
		return
	}
	s.atender(ctx, payload, func(o sobre) {
		o.V = 1
		b, _ := json.Marshal(o)
		c.Publish(s.topic+"/"+env.S, b, false)
	})
}

func (s *p2pServer) atender(ctx context.Context, payload []byte, reply func(sobre)) {
	var env sobre
	if json.Unmarshal(payload, &env) != nil || env.V != 1 || !validSession(env.S) {
		return
	}

	s.mu.Lock()
	now := time.Now()
	locked := now.Before(s.lockUntil)
	_, repetida := s.seen[env.S]
	for k, t := range s.seen {
		if now.Sub(t) > 5*time.Minute {
			delete(s.seen, k)
		}
	}
	s.seen[env.S] = now
	busy := s.peers >= maxPeers
	s.mu.Unlock()
	if repetida {
		return
	}
	if locked {
		reply(sobre{Err: "locked"})
		return
	}

	eph, err1 := b64.DecodeString(env.E)
	nonce, err2 := b64.DecodeString(env.N)
	ct, err3 := b64.DecodeString(env.C)
	if err1 != nil || err2 != nil || err3 != nil {
		return
	}
	shared, err := s.compartido(eph)
	if err != nil {
		return
	}
	var key, plain []byte
	var con llave
	err = errors.New("ninguna llave abre")
	for _, l := range s.llaves() {
		k := mezclar(shared, l.k, eph)
		if p, e := abrir(k, nonce, ct); e == nil {
			key, plain, con, err = k, p, l, nil
			break
		}
	}
	var off contenido
	if err != nil || json.Unmarshal(plain, &off) != nil || off.S != env.S {
		s.fallo()
		reply(sobre{Err: "auth"})
		return
	}
	if d := time.Since(time.UnixMilli(off.TS)); d > 2*time.Minute || d < -2*time.Minute {
		reply(sobre{Err: "clock"})
		return
	}
	if busy {
		reply(sobre{Err: "busy"})
		return
	}

	answer, err := s.newPeer(ctx, off.SDP, nuevaVisita(con))
	if err != nil {
		log.Printf("webrtc: %v", err)
		reply(sobre{Err: "webrtc"})
		return
	}
	plainAns, _ := json.Marshal(contenido{SDP: answer, S: env.S})
	n, cta, err := sellar(key, plainAns)
	if err != nil {
		return
	}
	reply(sobre{N: b64.EncodeToString(n), C: b64.EncodeToString(cta)})
}

func (s *p2pServer) fallo() {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	if now.Sub(s.lastFail) > forgetFails {
		s.rounds = 0
	}
	s.lastFail = now
	kept := s.fails[:0]
	for _, t := range s.fails {
		if now.Sub(t) < failWindow {
			kept = append(kept, t)
		}
	}
	s.fails = append(kept, now)
	if len(s.fails) >= maxFails {
		// Cada bloqueo seguido dura el doble: 2, 4, 8… minutos, hasta 1 hora.
		d := min(lockTime<<min(s.rounds, 10), maxLock)
		s.rounds++
		s.lockUntil = now.Add(d)
		s.fails = nil
		log.Printf("demasiados intentos fallidos: bloqueado %v", d)
		go avisarBloqueo(d)
	}
}

// avisarBloqueo le dice a la app que muestre un aviso en la pantalla de la TV.
func avisarBloqueo(d time.Duration) {
	b, _ := json.Marshal(map[string]any{"event": "locked", "secs": int(d.Seconds())})
	outMu.Lock()
	defer outMu.Unlock()
	fmt.Fprintln(os.Stdout, string(b))
}

// avisarQR: el código ya se usó; la app pone otro en la pantalla.
func avisarQR() {
	outMu.Lock()
	defer outMu.Unlock()
	fmt.Fprintln(os.Stdout, `{"event":"qr"}`)
}

func (s *p2pServer) addPeer(d int) {
	s.mu.Lock()
	s.peers += d
	s.mu.Unlock()
	s.report()
}

// newPeer acepta la oferta WebRTC y devuelve la respuesta (con todos los candidatos).
func (s *p2pServer) newPeer(ctx context.Context, offer string, v *visita) (string, error) {
	se := webrtc.SettingEngine{}
	se.SetICEMulticastDNSMode(ice.MulticastDNSModeDisabled)
	if n := p2pNet(); n != nil {
		se.SetNet(n)
	}
	api := webrtc.NewAPI(webrtc.WithSettingEngine(se))
	pc, err := api.NewPeerConnection(webrtc.Configuration{
		ICEServers: []webrtc.ICEServer{{URLs: s.stun}},
	})
	if err != nil {
		return "", err
	}
	v.pc = pc
	s.addPeer(1)
	var once sync.Once
	cerrar := func() {
		once.Do(func() {
			pc.Close()
			s.addPeer(-1)
		})
	}
	// Si en 30 s no se conecta, se abandona.
	conectado := make(chan struct{})
	go func() {
		select {
		case <-conectado:
		case <-time.After(30 * time.Second):
			cerrar()
		}
	}()
	var conOnce sync.Once
	pc.OnConnectionStateChange(func(st webrtc.PeerConnectionState) {
		log.Printf("conexión: %s", st)
		switch st {
		case webrtc.PeerConnectionStateConnected:
			conOnce.Do(func() {
				close(conectado)
				// El código QR sirve una sola vez: el segundo que llegue con él se queda fuera.
				if v.llave.modo == modoQR {
					if !s.gastarQR(v.llave.k) {
						go cerrar()
						return
					}
					avisarQR()
				}
			})
		case webrtc.PeerConnectionStateFailed, webrtc.PeerConnectionStateClosed, webrtc.PeerConnectionStateDisconnected:
			if st != webrtc.PeerConnectionStateDisconnected {
				cerrar()
			}
		}
	})
	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		switch {
		case dc.Label() == "api":
			s.serveAPI(ctx, dc, v)
		case strings.HasPrefix(dc.Label(), "emitir?"):
			s.serveEmision(ctx, dc, v, strings.TrimPrefix(dc.Label(), "emitir?"))
		case strings.HasPrefix(dc.Label(), "ws?"):
			s.serveWS(ctx, dc, v, strings.TrimPrefix(dc.Label(), "ws?"))
		default:
			dc.Close()
		}
	})

	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer}); err != nil {
		cerrar()
		return "", err
	}
	ans, err := pc.CreateAnswer(nil)
	if err != nil {
		cerrar()
		return "", err
	}
	// No hace falta esperar todas las direcciones: con la de internet basta (en casa se usa la del wifi).
	gathered := webrtc.GatheringCompletePromise(pc)
	publica := make(chan struct{})
	var pubOnce sync.Once
	pc.OnICECandidate(func(c *webrtc.ICECandidate) {
		if c != nil && c.Typ == webrtc.ICECandidateTypeSrflx {
			pubOnce.Do(func() { time.AfterFunc(100*time.Millisecond, func() { close(publica) }) })
		}
	})
	if err := pc.SetLocalDescription(ans); err != nil {
		cerrar()
		return "", err
	}
	select {
	case <-gathered:
	case <-publica:
	case <-time.After(4 * time.Second):
	}
	return pc.LocalDescription().SDP, nil
}

// headers: quién llega y cómo entró. La app solo las cree si traen el secreto.
func (s *p2pServer) headers(v *visita) http.Header {
	h := http.Header{}
	h.Set("X-Tvespejo-Remote", "1")
	h.Set("X-Tvespejo-Client", "p2p")
	if s.secret != "" {
		h.Set("X-Tvespejo-Bridge", s.secret)
	}
	h.Set("X-Tvespejo-Visita", v.id)
	if s.vigente(v.llave) {
		h.Set("X-Tvespejo-Modo", v.llave.modo)
	} else {
		h.Set("X-Tvespejo-Modo", "vencida")
	}
	if v.cerca() {
		h.Set("X-Tvespejo-Cerca", "1")
	}
	return h
}

type apiReq struct {
	I int    `json:"i"`
	M string `json:"m"`
	P string `json:"p"`
	B string `json:"b"`
}

type apiResp struct {
	I int    `json:"i"`
	S int    `json:"s"`
	B string `json:"b"`
}

// serveAPI: peticiones HTTP sencillas (/check, /info, /p2p-token…) por el canal "api".
func (s *p2pServer) serveAPI(ctx context.Context, dc *webrtc.DataChannel, v *visita) {
	client := &http.Client{Timeout: 20 * time.Second}
	dc.OnMessage(func(m webrtc.DataChannelMessage) {
		var r apiReq
		if !m.IsString || json.Unmarshal(m.Data, &r) != nil || !strings.HasPrefix(r.P, "/") || strings.HasPrefix(r.P, "//") {
			return
		}
		go func() {
			resp := apiResp{I: r.I, S: 502, B: "La TV no responde."}
			method := r.M
			if method == "" {
				method = "GET"
			}
			req, err := http.NewRequestWithContext(ctx, method, "http://"+s.target+r.P, strings.NewReader(r.B))
			if err == nil {
				req.Header = s.headers(v)
				if r.B != "" {
					req.Header.Set("Content-Type", "application/json")
				}
				if res, err := client.Do(req); err == nil {
					body, _ := io.ReadAll(io.LimitReader(res.Body, 1<<20))
					res.Body.Close()
					resp.S, resp.B = res.StatusCode, string(body)
				}
			}
			b, _ := json.Marshal(resp)
			dc.SendText(string(b))
		}()
	})
}

// serveWS une un canal "ws?<consulta>" con el WebSocket local del video y el control.
// Si la conexión al celular se atrasa, descarta aquí (no en la TV), igual que el
// servidor: sonido y cuadros intermedios primero, y luego pide un cuadro clave.
func (s *p2pServer) serveWS(ctx context.Context, dc *webrtc.DataChannel, v *visita, query string) {
	dc.OnOpen(func() {
		wctx, cancel := context.WithCancel(ctx)
		ws, _, err := websocket.Dial(wctx, "ws://"+s.target+"/ws?"+query, &websocket.DialOptions{HTTPHeader: s.headers(v)})
		if err != nil {
			log.Printf("ws local: %v", err)
			cancel()
			dc.Close()
			return
		}
		ws.SetReadLimit(16 << 20)
		dc.OnMessage(func(m webrtc.DataChannelMessage) {
			if m.IsString {
				ws.Write(wctx, websocket.MessageText, m.Data)
			} else {
				ws.Write(wctx, websocket.MessageBinary, m.Data) // voz del karaoke
			}
		})
		dc.OnClose(func() {
			cancel()
			ws.Close(websocket.StatusNormalClosure, "")
		})
		go func() {
			defer dc.Close()
			defer cancel()
			needKey := false
			for {
				typ, data, err := ws.Read(wctx)
				if err != nil {
					return
				}
				if typ == websocket.MessageText {
					if dc.SendText(string(data)) != nil {
						return
					}
					continue
				}
				if len(data) == 0 {
					continue
				}
				buffered := dc.BufferedAmount()
				switch data[0] {
				case 4: // sonido
					if buffered > 192<<10 {
						continue
					}
				case 3: // JPEG
					if buffered > 128<<10 {
						continue
					}
				case 2: // cuadro intermedio
					if needKey {
						continue
					}
					if buffered > 512<<10 {
						needKey = true
						ws.Write(wctx, websocket.MessageText, []byte(`{"t":"keyframe"}`))
						continue
					}
				case 1: // cuadro clave
					if buffered > 1536<<10 {
						needKey = true
						ws.Write(wctx, websocket.MessageText, []byte(`{"t":"keyframe"}`))
						continue
					}
					needKey = false
				}
				if sendChunked(dc, data) != nil {
					return
				}
			}
		}()
	})
}

// sendChunked parte los mensajes grandes: [0|datos] entero, [1|datos] sigue, [2|datos] último.
func sendChunked(dc *webrtc.DataChannel, data []byte) error {
	if len(data) <= chunkSize {
		return dc.Send(append([]byte{0}, data...))
	}
	for off := 0; off < len(data); off += chunkSize {
		end := off + chunkSize
		flag := byte(1)
		if end >= len(data) {
			end = len(data)
			flag = 2
		}
		var b bytes.Buffer
		b.WriteByte(flag)
		b.Write(data[off:end])
		if err := dc.Send(b.Bytes()); err != nil {
			return err
		}
	}
	return nil
}
