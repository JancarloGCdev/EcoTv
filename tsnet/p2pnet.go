package main

// Android 11+ no deja a las apps leer la tabla de enlaces por netlink
// (RTM_GETLINK), que es lo que usa net.Interfaces() de Go: Pion falla con
// "netlinkrib: permission denied" y no puede conectar. Aqui se arma la lista
// de interfaces con ioctl(SIOCGIFCONF), que Android si permite, y si aun asi
// no sale nada, con la IP que el sistema elige para salir a internet.

import (
	"fmt"
	"log"
	"net"
	"syscall"
	"unsafe"

	"github.com/pion/transport/v5"
	"github.com/pion/transport/v5/stdnet"
)

type ifNet struct {
	*stdnet.Net
	ifs []*transport.Interface
}

func (n *ifNet) Interfaces() ([]*transport.Interface, error) { return n.ifs, nil }

func (n *ifNet) InterfaceByIndex(index int) (*transport.Interface, error) {
	for _, ifc := range n.ifs {
		if ifc.Index == index {
			return ifc, nil
		}
	}
	return nil, fmt.Errorf("%w: index=%d", transport.ErrInterfaceNotFound, index)
}

func (n *ifNet) InterfaceByName(name string) (*transport.Interface, error) {
	for _, ifc := range n.ifs {
		if ifc.Name == name {
			return ifc, nil
		}
	}
	return nil, fmt.Errorf("%w: %s", transport.ErrInterfaceNotFound, name)
}

// p2pNet devuelve la red para Pion, o nil si la de siempre funciona.
func p2pNet() transport.Net {
	std, err := stdnet.NewNet()
	if err == nil {
		if ifs, _ := std.Interfaces(); len(ifs) > 0 {
			return nil
		}
	}
	ifs := ioctlInterfaces()
	if len(ifs) == 0 {
		ifs = routeInterface()
	}
	names := []string{}
	for _, i := range ifs {
		names = append(names, i.Name)
	}
	log.Printf("interfaces (sin netlink): %v", names)
	return &ifNet{Net: std, ifs: ifs}
}

const (
	siocgifconf    = 0x8912
	siocgifflags   = 0x8913
	siocgifnetmask = 0x891b
	siocgifindex   = 0x8933
)

// ifreq: nombre (16 bytes) + union de 16 bytes en 32 bits o 24 en 64 bits.
const ifreqSize = 16 + 16 + (unsafe.Sizeof(uintptr(0))-4)*2

func ioctl(fd int, req uintptr, arg unsafe.Pointer) error {
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, uintptr(fd), req, uintptr(arg)); e != 0 {
		return e
	}
	return nil
}

func ioctlInterfaces() []*transport.Interface {
	fd, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_DGRAM, 0)
	if err != nil {
		return nil
	}
	defer syscall.Close(fd)

	buf := make([]byte, 64*ifreqSize)
	var conf struct {
		len int32
		_   [unsafe.Sizeof(uintptr(0)) - 4]byte
		ptr uintptr
	}
	conf.len = int32(len(buf))
	conf.ptr = uintptr(unsafe.Pointer(&buf[0]))
	if ioctl(fd, siocgifconf, unsafe.Pointer(&conf)) != nil {
		return nil
	}

	var out []*transport.Interface
	for off := 0; off+int(ifreqSize) <= int(conf.len); off += int(ifreqSize) {
		req := buf[off : off+int(ifreqSize)]
		name := string(req[:16])
		for i := 0; i < len(name); i++ {
			if name[i] == 0 {
				name = name[:i]
				break
			}
		}
		if req[16] != syscall.AF_INET {
			continue
		}
		ip := net.IPv4(req[20], req[21], req[22], req[23])

		q := make([]byte, ifreqSize)
		copy(q, name)
		var flags net.Flags
		if ioctl(fd, siocgifflags, unsafe.Pointer(&q[0])) == nil {
			f := uint16(q[16]) | uint16(q[17])<<8
			if f&syscall.IFF_UP != 0 {
				flags |= net.FlagUp
			}
			if f&syscall.IFF_LOOPBACK != 0 {
				flags |= net.FlagLoopback
			}
			if f&syscall.IFF_RUNNING != 0 {
				flags |= net.FlagRunning
			}
			if f&syscall.IFF_MULTICAST != 0 {
				flags |= net.FlagMulticast
			}
		}
		mask := net.CIDRMask(24, 32)
		copy(q, make([]byte, len(q)))
		copy(q, name)
		if ioctl(fd, siocgifnetmask, unsafe.Pointer(&q[0])) == nil {
			mask = net.IPv4Mask(q[20], q[21], q[22], q[23])
		}
		copy(q, make([]byte, len(q)))
		copy(q, name)
		index := len(out) + 1
		if ioctl(fd, siocgifindex, unsafe.Pointer(&q[0])) == nil {
			index = int(int32(uint32(q[16]) | uint32(q[17])<<8 | uint32(q[18])<<16 | uint32(q[19])<<24))
		}

		ifc := transport.NewInterface(net.Interface{Index: index, MTU: 1500, Name: name, Flags: flags})
		ifc.AddAddress(&net.IPNet{IP: ip, Mask: mask})
		out = append(out, ifc)
	}
	return out
}

// routeInterface: la IP local que se usaria para llegar a internet.
func routeInterface() []*transport.Interface {
	c, err := net.Dial("udp4", "8.8.8.8:53")
	if err != nil {
		return nil
	}
	defer c.Close()
	ip := c.LocalAddr().(*net.UDPAddr).IP
	ifc := transport.NewInterface(net.Interface{Index: 1, MTU: 1500, Name: "red", Flags: net.FlagUp | net.FlagRunning})
	ifc.AddAddress(&net.IPNet{IP: ip, Mask: net.CIDRMask(24, 32)})
	return []*transport.Interface{ifc}
}
