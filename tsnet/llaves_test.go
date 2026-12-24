package main

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/pion/webrtc/v4"
)

func azar() string { b := make([]byte, 32); rand.Read(b); return hex.EncodeToString(b) }

func servidor(t *testing.T) (*p2pServer, *http.Header) {
	t.Helper()
	priv, _ := ecdh.P256().GenerateKey(rand.Reader)
	var ultima http.Header
	h := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ultima = r.Header.Clone()
		io.WriteString(w, "ok")
	}))
	t.Cleanup(h.Close)
	return &p2pServer{topic: "t", priv: priv, target: strings.TrimPrefix(h.URL, "http://"), secret: "x",
		online: map[string]bool{}, seen: map[string]time.Time{}}, &ultima
}

// llamar hace lo mismo que la página; devuelve el error que contesta la TV o el canal "api".
func llamar(t *testing.T, s *p2pServer, k string) (string, *webrtc.DataChannel, *webrtc.PeerConnection) {
	t.Helper()
	pc, err := webrtc.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { pc.Close() })
	dc, _ := pc.CreateDataChannel("api", nil)
	abierto := make(chan struct{})
	dc.OnOpen(func() { close(abierto) })
	of, _ := pc.CreateOffer(nil)
	listo := webrtc.GatheringCompletePromise(pc)
	pc.SetLocalDescription(of)
	<-listo
	eph, _ := ecdh.P256().GenerateKey(rand.Reader)
	shared, _ := eph.ECDH(s.priv.PublicKey())
	key := mezclar(shared, llaveDe(k), eph.PublicKey().Bytes())
	sid := azar()[:16]
	plain, _ := json.Marshal(contenido{SDP: pc.LocalDescription().SDP, TS: time.Now().UnixMilli(), S: sid})
	n, ct, _ := sellar(key, plain)
	env, _ := json.Marshal(sobre{V: 1, S: sid, E: b64.EncodeToString(eph.PublicKey().Bytes()), N: b64.EncodeToString(n), C: b64.EncodeToString(ct)})
	var r sobre
	s.atender(context.Background(), env, func(o sobre) { r = o })
	if r.Err != "" {
		return r.Err, nil, pc
	}
	n, _ = b64.DecodeString(r.N)
	ct, _ = b64.DecodeString(r.C)
	p, err := abrir(key, n, ct)
	if err != nil {
		t.Fatal("la respuesta no abre con la misma llave")
	}
	var a contenido
	json.Unmarshal(p, &a)
	pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: a.SDP})
	select {
	case <-abierto:
		return "", dc, pc
	case <-time.After(8 * time.Second):
		return "sin canal", nil, pc
	}
}

func pedir(t *testing.T, dc *webrtc.DataChannel, p string) {
	t.Helper()
	ch := make(chan struct{}, 1)
	dc.OnMessage(func(webrtc.DataChannelMessage) { ch <- struct{}{} })
	b, _ := json.Marshal(apiReq{I: 1, P: p})
	dc.SendText(string(b))
	select {
	case <-ch:
	case <-time.After(5 * time.Second):
		t.Fatal("la TV no contestó")
	}
}

func TestQRSirveUnaVez(t *testing.T) {
	s, h := servidor(t)
	q := azar()
	if e, _, _ := llamar(t, s, q); e != "auth" {
		t.Fatalf("un código que no está en pantalla entró: %q", e)
	}
	s.orden("qr " + q + " 60")
	e, dc, _ := llamar(t, s, q)
	if e != "" {
		t.Fatalf("el código de la pantalla no entró: %s", e)
	}
	pedir(t, dc, "/x")
	if h.Get("X-Tvespejo-Modo") != "qr" || h.Get("X-Tvespejo-Cerca") != "1" || h.Get("X-Tvespejo-Visita") == "" {
		t.Fatalf("cabeceras: %v", *h)
	}
	if e, _, _ := llamar(t, s, q); e != "auth" {
		t.Fatalf("el código sirvió dos veces: %q", e)
	}
}

func TestQRCaduca(t *testing.T) {
	s, _ := servidor(t)
	q := azar()
	s.orden("qr " + q + " 0")
	if e, _, _ := llamar(t, s, q); e != "auth" {
		t.Fatalf("un código vencido entró: %q", e)
	}
	s.orden("qr " + q + " 60")
	s.orden("qr fin 0")
	if len(s.llaves()) != 0 {
		t.Fatal("el código sigue valiendo después de quitarlo de la pantalla")
	}
}

func TestClaveYEquipo(t *testing.T) {
	s, h := servidor(t)
	c, eq := azar(), azar()
	s.orden("clave " + c)
	s.orden("equipos " + azar() + "," + eq)
	e, dc, _ := llamar(t, s, eq)
	if e != "" {
		t.Fatal("el equipo recordado no entró: " + e)
	}
	pedir(t, dc, "/x")
	if h.Get("X-Tvespejo-Modo") != "equipo" {
		t.Fatal("modo " + h.Get("X-Tvespejo-Modo"))
	}
	e, dc, _ = llamar(t, s, c)
	if e != "" {
		t.Fatal("la contraseña no entró: " + e)
	}
	pedir(t, dc, "/x")
	if h.Get("X-Tvespejo-Modo") != "clave" {
		t.Fatal("modo " + h.Get("X-Tvespejo-Modo"))
	}
	// Cambia la contraseña: quien sigue conectado con la anterior ya no puede pedir otro token.
	s.orden("clave " + azar())
	s.orden("equipos -")
	pedir(t, dc, "/x")
	if h.Get("X-Tvespejo-Modo") != "vencida" {
		t.Fatal("modo " + h.Get("X-Tvespejo-Modo"))
	}
	if e, _, _ := llamar(t, s, eq); e != "auth" {
		t.Fatal("un equipo quitado volvió a entrar")
	}
}

func TestSinLlavesNadieEntra(t *testing.T) {
	s, _ := servidor(t)
	s.orden("clave -")
	if e, _, _ := llamar(t, s, strings.Repeat("00", 32)); e != "auth" {
		t.Fatalf("entró sin perfil ni código: %q", e)
	}
}

func TestMismaRed(t *testing.T) {
	for _, c := range []struct {
		l, r string
		si   bool
	}{
		{"192.168.1.5", "192.168.1.9", true}, {"192.168.1.5", "181.50.3.4", false}, {"100.64.0.2", "100.70.1.1", false},
		{"2800:e2:1:2::5", "2800:e2:1:2:aa::9", true}, {"2800:e2:1:2::5", "2800:e2:1:3::9", false}, {"192.168.1.5", "2800:e2::1", false}, {"x", "y", false},
	} {
		if mismaRed(c.l, c.r) != c.si {
			t.Errorf("%s ↔ %s: %v", c.l, c.r, !c.si)
		}
	}
}
