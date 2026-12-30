//go:build android && !ts_omit_acme

package tsnet_bridge

import (
	"net/http"

	"tailscale.com/ipn/localapi"
)

func init() {
	localapi.Register("cert/", func(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
		serveCertHandler(h.PermitWrite, h.PermitCert, h.LocalBackend(), w, r)
	})
}
