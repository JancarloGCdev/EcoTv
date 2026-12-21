// Ayudante de acceso remoto de TV Espejo. Tiene dos modos:
//
//   - "p2p" (p2p.go): acceso con ID y contraseña, sin cuentas, con WebRTC.
//   - por defecto: Tailscale (opción avanzada), descrito abajo.
//
// Es un pequeño programa en Go que lleva Tailscale por dentro (tsnet) y
// publica la página de la TV en internet con Tailscale Funnel:
//
//	https://<nombre>.<tu-red>.ts.net  ->  http://127.0.0.1:8080 (servidor de la TV)
//
// La app de Android lo empaqueta como lib*.so (para que el sistema lo instale
// con permiso de ejecución) y lo arranca como proceso hijo. Se comunican así:
//
//   - stdout: una línea JSON por cada cambio de estado (ver type estado).
//   - stdin:  órdenes de una palabra: "logout" (cerrar sesión de Tailscale y salir)
//     o "quit" (salir).
//   - stderr: registro para depurar (la app lo pasa a logcat).
//
// Privacidad: se compila con la etiqueta ts_omit_logtail, así que no se
// envían registros a log.tailscale.com.
package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"

	_ "tailscale.com/feature/androidbin" // interfaces, DNS y certificados en Android
	"tailscale.com/ipn"
	"tailscale.com/tsnet"
)

// estado es lo que la app muestra en la pantalla de la TV.
type estado struct {
	// starting | login | enable | running | error
	State string `json:"state"`
	// Enlace para iniciar sesión en Tailscale (state = login).
	AuthURL string `json:"authURL,omitempty"`
	// Enlace para activar Funnel/HTTPS en la red de Tailscale (state = enable).
	EnableURL string `json:"enableURL,omitempty"`
	// Dirección pública para abrir desde el iPhone (state = running).
	URL string `json:"url,omitempty"`
	// Explicación para la persona (en español).
	Msg string `json:"msg,omitempty"`
}

var (
	outMu   sync.Mutex
	ultimo  string
	publish = func(e estado) {
		b, _ := json.Marshal(e)
		outMu.Lock()
		defer outMu.Unlock()
		if string(b) == ultimo {
			return
		}
		ultimo = string(b)
		fmt.Fprintln(os.Stdout, string(b))
	}
)

func main() {
	// "p2p": acceso con ID y contraseña (ver p2p.go). Si no, Tailscale.
	if len(os.Args) > 1 && os.Args[1] == "p2p" {
		runP2P(os.Args[2:])
		return
	}
	runTailscale()
}

func runTailscale() {
	dir := flag.String("dir", "", "carpeta donde se guarda el estado de Tailscale")
	hostname := flag.String("hostname", "tv-espejo", "nombre del equipo en la red de Tailscale")
	target := flag.String("target", "127.0.0.1:8080", "servidor local de la TV")
	control := flag.String("control", "", "servidor de coordinación (vacío = Tailscale; o la URL de tu Headscale)")
	flag.Parse()
	log.SetFlags(log.Ltime)
	log.SetPrefix("tsnet: ")
	if *dir == "" {
		log.Fatal("falta -dir")
	}

	publish(estado{State: "starting", Msg: "Iniciando…"})

	srv := &tsnet.Server{
		Dir:        *dir,
		Hostname:   *hostname,
		ControlURL: *control,
		UserLogf:   log.Printf,
		Logf:       func(string, ...any) {}, // el registro detallado es muy ruidoso
	}
	defer srv.Close()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go leerOrdenes(ctx, cancel, srv)

	if err := srv.Start(); err != nil {
		fallo("No se pudo iniciar Tailscale", err)
	}
	lc, err := srv.LocalClient()
	if err != nil {
		fallo("No se pudo iniciar Tailscale", err)
	}

	// 1) Esperar a que haya sesión iniciada. Mientras tanto, mostrar el enlace.
	for {
		if ctx.Err() != nil {
			return
		}
		st, err := lc.StatusWithoutPeers(ctx)
		if err == nil {
			switch st.BackendState {
			case ipn.Running.String():
				goto conectado
			case ipn.NeedsLogin.String():
				if st.AuthURL != "" {
					publish(estado{State: "login", AuthURL: st.AuthURL,
						Msg: "Escanea el código con el iPhone e inicia sesión en Tailscale."})
				}
			case ipn.NeedsMachineAuth.String():
				publish(estado{State: "login",
					Msg: "Falta aprobar este equipo en el panel de Tailscale."})
			}
		}
		esperar(ctx, 2*time.Second)
	}

conectado:
	// 2) Comprobar que Funnel y HTTPS estén permitidos; si no, mostrar el enlace para activarlos.
	var dominio string
	for {
		if ctx.Err() != nil {
			return
		}
		st, err := lc.StatusWithoutPeers(ctx)
		if err != nil {
			esperar(ctx, 2*time.Second)
			continue
		}
		errFunnel := ipn.CheckFunnelAccess(443, st.Self)
		if errFunnel == nil && len(st.CertDomains) > 0 {
			dominio = st.CertDomains[0]
			break
		}
		e := estado{State: "enable", Msg: "Activa HTTPS y Funnel en tu red de Tailscale (un solo paso)."}
		if q, err := lc.QueryFeature(ctx, "funnel"); err == nil && q.URL != "" {
			e.EnableURL = q.URL
		} else if err != nil {
			log.Printf("query-feature: %v", err)
		}
		publish(e)
		esperar(ctx, 4*time.Second)
	}

	// 3) Publicar en internet.
	ln, err := srv.ListenFunnel("tcp", ":443")
	if err != nil {
		fallo("No se pudo publicar con Funnel", err)
	}
	defer ln.Close()

	// Pedir el certificado ya, para que la primera visita no tarde.
	go func() {
		c, cc := context.WithTimeout(ctx, 2*time.Minute)
		defer cc()
		if _, _, err := lc.CertPair(c, dominio); err != nil {
			log.Printf("certificado: %v", err)
		}
	}()

	url := "https://" + dominio
	publish(estado{State: "running", URL: url, Msg: "Funciona desde cualquier lugar."})
	log.Printf("publicado en %s", url)

	h := &http.Server{
		Handler:           proxy(*target),
		ReadHeaderTimeout: 20 * time.Second,
		ConnContext: func(c context.Context, conn net.Conn) context.Context {
			return context.WithValue(c, claveIP{}, ipCliente(conn))
		},
	}
	go func() {
		<-ctx.Done()
		h.Close()
	}()
	if err := h.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) && ctx.Err() == nil {
		fallo("El acceso remoto se detuvo", err)
	}
}

type claveIP struct{}

// ipCliente devuelve la dirección real de quien se conecta: por Funnel viene
// en FunnelConn.Src; dentro de la red de Tailscale es la dirección del equipo.
func ipCliente(c net.Conn) string {
	if t, ok := c.(*tls.Conn); ok {
		c = t.NetConn()
	}
	for i := 0; i < 4; i++ {
		if fc, ok := c.(*ipn.FunnelConn); ok {
			return fc.Src.Addr().String()
		}
		u, ok := c.(interface{ Unwrap() net.Conn })
		if !ok {
			break
		}
		c = u.Unwrap()
	}
	if host, _, err := net.SplitHostPort(c.RemoteAddr().String()); err == nil {
		return host
	}
	return "?"
}

// proxy reenvía todo (incluido el WebSocket del video) al servidor de la TV y
// le avisa, con cabeceras propias, que la visita llega desde fuera de casa.
func proxy(target string) http.Handler {
	dst := &url.URL{Scheme: "http", Host: target}
	return &httputil.ReverseProxy{
		Rewrite: func(r *httputil.ProxyRequest) {
			r.SetURL(dst)
			r.Out.Host = r.In.Host
			ip, _ := r.In.Context().Value(claveIP{}).(string)
			// Nadie de fuera puede fingir estas cabeceras: se reemplazan siempre.
			r.Out.Header.Del("X-Tvespejo-Remote")
			r.Out.Header.Del("X-Tvespejo-Client")
			r.Out.Header.Set("X-Tvespejo-Remote", "1")
			r.Out.Header.Set("X-Tvespejo-Client", ip)
		},
		FlushInterval: -1, // video en vivo: no acumular
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			http.Error(w, "La TV no está transmitiendo ahora mismo. Inicia «Compartir pantalla» en la TV.", http.StatusBadGateway)
		},
	}
}

func leerOrdenes(ctx context.Context, cancel context.CancelFunc, srv *tsnet.Server) {
	sc := bufio.NewScanner(os.Stdin)
	for sc.Scan() {
		switch strings.TrimSpace(sc.Text()) {
		case "logout":
			if lc, err := srv.LocalClient(); err == nil {
				c, cc := context.WithTimeout(ctx, 15*time.Second)
				if err := lc.Logout(c); err != nil {
					log.Printf("logout: %v", err)
				}
				cc()
			}
			cancel()
			srv.Close()
			os.Exit(0)
		case "quit":
			cancel()
			srv.Close()
			os.Exit(0)
		}
	}
	// Si la app se cierra, stdin se cierra: salir también.
	cancel()
	srv.Close()
	os.Exit(0)
}

func esperar(ctx context.Context, d time.Duration) {
	select {
	case <-ctx.Done():
	case <-time.After(d):
	}
}

func fallo(msg string, err error) {
	log.Printf("%s: %v", msg, err)
	publish(estado{State: "error", Msg: msg + ": " + err.Error()})
	os.Exit(1)
}
