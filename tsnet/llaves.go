package main

// Las llaves con las que un celular puede entrar. Todas son secretos que solo
// conocen la TV y ese celular; con ellas se cifra la oferta (ver p2p.go).
//
//   - clave:  sale de la contraseña del perfil.
//   - qr:     va dentro del código QR de la pantalla. Es al azar (128 bits),
//             sirve una sola vez y caduca en minutos.
//   - equipo: la de un celular que entró con el QR y quedó recordado. Solo
//             abre el canal: para usar la TV hace falta además su token.
//
// Al celular nunca se le pregunta cuál usa: la TV las prueba todas, así que en
// el servidor de encuentro no se ve quién entra ni cómo.

import (
	"crypto/rand"
	"encoding/hex"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"time"

	"github.com/pion/webrtc/v4"
)

const (
	modoClave  = "clave"
	modoQR     = "qr"
	modoEquipo = "equipo"
	maxQR      = 4
	maxEquipos = 40
)

type llave struct {
	k     []byte
	modo  string
	vence time.Time // solo la del QR
}

// visita es un celular ya conectado y la llave con la que entró.
type visita struct {
	id    string
	llave llave
	pc    *webrtc.PeerConnection
}

func nuevaVisita(l llave) *visita {
	b := make([]byte, 8)
	rand.Read(b)
	return &visita{id: hex.EncodeToString(b), llave: l}
}

func llaveDe(s string) []byte {
	b, err := hex.DecodeString(strings.TrimSpace(s))
	if err != nil || len(b) != 32 {
		return nil
	}
	return b
}

// orden aplica lo que manda la app por la entrada estándar:
//
//	clave <hex|->        la del perfil ("-" = no hay perfil)
//	equipos <hex,…|->    las de los equipos recordados
//	qr <hex> <segundos>  un código nuevo en la pantalla
//	qr fin <segundos>    la pantalla ya no lo muestra: que caduque pronto
func (s *p2pServer) orden(linea string) bool {
	f := strings.Fields(linea)
	if len(f) < 2 {
		return false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	switch f[0] {
	case "clave":
		s.k = llaveDe(f[1])
	case "equipos":
		s.equipos = nil
		for _, h := range strings.Split(f[1], ",") {
			if k := llaveDe(h); k != nil && len(s.equipos) < maxEquipos {
				s.equipos = append(s.equipos, k)
			}
		}
	case "qr":
		if len(f) != 3 {
			return false
		}
		n, err := strconv.Atoi(f[2])
		if err != nil || n < 0 {
			return false
		}
		vence := time.Now().Add(time.Duration(n) * time.Second)
		if f[1] == "fin" {
			for i := range s.qrs {
				if s.qrs[i].vence.After(vence) {
					s.qrs[i].vence = vence
				}
			}
			return true
		}
		k := llaveDe(f[1])
		if k == nil {
			return false
		}
		s.qrs = append(s.qrs, llave{k: k, modo: modoQR, vence: vence})
		if len(s.qrs) > maxQR {
			s.qrs = s.qrs[len(s.qrs)-maxQR:]
		}
	default:
		return false
	}
	return true
}

// llaves que valen en este momento.
func (s *p2pServer) llaves() []llave {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []llave
	if len(s.k) == 32 {
		out = append(out, llave{k: s.k, modo: modoClave})
	}
	now := time.Now()
	vivos := s.qrs[:0]
	for _, q := range s.qrs {
		if now.Before(q.vence) {
			vivos = append(vivos, q)
		}
	}
	s.qrs = vivos
	out = append(out, vivos...)
	for _, k := range s.equipos {
		out = append(out, llave{k: k, modo: modoEquipo})
	}
	return out
}

// gastarQR lo quita de la lista: false si ya lo había usado otro o venció.
func (s *p2pServer) gastarQR(k []byte) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i, q := range s.qrs {
		if string(q.k) == string(k) {
			s.qrs = append(append([]llave{}, s.qrs[:i]...), s.qrs[i+1:]...)
			return time.Now().Before(q.vence)
		}
	}
	return false
}

// vigente: ¿la llave con la que entró sigue valiendo? (la del QR se gasta al entrar)
func (s *p2pServer) vigente(l llave) bool {
	if l.modo == modoQR {
		return true
	}
	for _, x := range s.llaves() {
		if x.modo == l.modo && string(x.k) == string(l.k) {
			return true
		}
	}
	return false
}

// cerca: el celular está en la misma red que la TV.
func (v *visita) cerca() bool {
	if v.pc == nil || v.pc.SCTP() == nil || v.pc.SCTP().Transport() == nil {
		return false
	}
	par, err := v.pc.SCTP().Transport().ICETransport().GetSelectedCandidatePair()
	if err != nil || par == nil || par.Local == nil || par.Remote == nil {
		return false
	}
	return mismaRed(par.Local.Address, par.Remote.Address)
}

func mismaRed(local, remoto string) bool {
	r, err := netip.ParseAddr(remoto)
	if err != nil {
		return false
	}
	r = r.Unmap().WithZone("")
	if r.IsPrivate() || r.IsLoopback() || r.IsLinkLocalUnicast() {
		return true
	}
	// IPv6: en casa las direcciones son públicas, pero comparten la red (/64).
	l, err := netip.ParseAddr(local)
	if err != nil || !r.Is6() || !l.Unmap().Is6() {
		return false
	}
	return net.IP(r.AsSlice()).Mask(net.CIDRMask(64, 128)).Equal(net.IP(l.WithZone("").AsSlice()).Mask(net.CIDRMask(64, 128)))
}
