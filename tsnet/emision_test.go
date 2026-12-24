package main

import (
	"bytes"
	"testing"
	"time"

	"github.com/pion/rtp"
	"github.com/pion/rtp/codecs"
)

func pk(seq uint16, ts uint32, fin bool, d ...byte) *rtp.Packet {
	return &rtp.Packet{Header: rtp.Header{SequenceNumber: seq, Timestamp: ts, Marker: fin}, Payload: d}
}

func numeros(ps []*rtp.Packet) (out []uint16) {
	for _, p := range ps {
		out = append(out, p.SequenceNumber)
	}
	return
}

func TestOrdenador(t *testing.T) {
	o := nuevoOrdenador(100 * time.Millisecond)
	t0 := time.Unix(0, 0)
	// Cruza el 65535 -> 0 y llega desordenado.
	pasos := []struct {
		seq    uint16
		ms     int
		quiere []uint16
		perdio bool
	}{
		{65534, 0, []uint16{65534}, false},
		{0, 5, nil, false},
		{65535, 10, []uint16{65535, 0}, false},
		{65535, 11, nil, false}, // repetido
		{2, 20, nil, false},     // falta el 1
		{3, 60, nil, false},
		{4, 130, []uint16{2, 3, 4}, true}, // se cansó de esperar
		{1, 131, nil, false},              // ya es tarde
		{5, 140, []uint16{5}, false},
	}
	for _, p := range pasos {
		l, perdio := o.meter(pk(p.seq, 0, false, 1), t0.Add(time.Duration(p.ms)*time.Millisecond))
		got := numeros(l)
		if len(got) != len(p.quiere) || perdio != p.perdio {
			t.Fatalf("seq %d: %v %v, quería %v %v", p.seq, got, perdio, p.quiere, p.perdio)
		}
		for i := range got {
			if got[i] != p.quiere[i] {
				t.Fatalf("seq %d: %v, quería %v", p.seq, got, p.quiere)
			}
		}
	}
}

func TestArmadorH264(t *testing.T) {
	clave := append([]byte{0, 0, 0, 1, 0x67, 1, 2, 3, 0, 0, 0, 1, 0x68, 4, 5, 0, 0, 0, 1, 0x65}, bytes.Repeat([]byte{7}, 4000)...)
	normal := append([]byte{0, 0, 0, 1, 0x41}, bytes.Repeat([]byte{9}, 3000)...)
	pay := &codecs.H264Payloader{}
	seq := uint16(10)
	trozos := func(d []byte, ts uint32) (ps []*rtp.Packet) {
		l := pay.Payload(1000, d)
		for i, x := range l {
			ps = append(ps, pk(seq, ts, i == len(l)-1, x...))
			seq++
		}
		return
	}
	a := nuevoArmador(false)
	pasar := func(ps []*rtp.Packet) (d []byte, k bool) {
		for _, p := range ps {
			if x, c := a.paquete(p); x != nil {
				d, k = x, c
			}
		}
		return
	}
	if d, _ := pasar(trozos(normal, 1)); d != nil {
		t.Fatal("entregó un cuadro antes del primero completo")
	}
	d, k := pasar(trozos(clave, 2))
	if !k || !bytes.HasSuffix(d, clave[len(clave)-4000:]) || !bytes.Contains(d, []byte{0x67, 1, 2, 3}) {
		t.Fatalf("clave mal armada: %v %d", k, len(d))
	}
	if d, k := pasar(trozos(normal, 3)); k || !bytes.Equal(d, normal) {
		t.Fatalf("cuadro normal mal armado: %v %d", k, len(d))
	}
	// Se pierde el comienzo de un cuadro clave: no debe salir nada de él.
	r := trozos(clave, 4)[2:]
	a.perdida(r[0])
	if d, _ := pasar(r); d != nil {
		t.Fatal("entregó un cuadro clave incompleto")
	}
	if d, _ := pasar(trozos(normal, 5)); d != nil {
		t.Fatal("entregó un cuadro que dependía del perdido")
	}
	if d, k := pasar(trozos(clave, 6)); d == nil || !k {
		t.Fatal("no se recuperó con el siguiente cuadro clave")
	}
}

func TestArmadorVP8(t *testing.T) {
	a := nuevoArmador(true)
	if d, k := a.paquete(pk(1, 1, true, 0x10, 0x10, 1, 2)); d == nil || !k {
		t.Fatal("clave VP8")
	}
	if d, k := a.paquete(pk(2, 2, true, 0x10, 0x11, 1, 2)); d == nil || k {
		t.Fatal("normal VP8")
	}
	if d, _ := a.paquete(pk(3, 3, true)); d != nil {
		t.Fatal("el relleno no es un cuadro")
	}
}
