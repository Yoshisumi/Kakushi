// Package main builds Kakushi's offline profile adapter. It never starts a
// proxy, opens a network connection or loads a provider. The selected core owns those.
package main

import "encoding/json"

func main() {}

type command struct {
	Action, Directory, Operation, Runtime string
	Kernel                                string `json:"kernel"`
	ResourceDirectory                     string
	GeoSource                             string
	TransparentPort, ResolverPort         int
	PreviewRootDNS                        bool
	Subscription                          bool
	Rules                                 []string
	Args                                  map[string]any
}

type response map[string]any

func run(r command) response {
	// Older clients omit the selector. Neither profile data nor an override
	// can select a shared library, and an unknown request never falls back.
	if r.Kernel != "" && r.Kernel != "concord" && r.Kernel != "kakusu" {
		return response{"error": "request"}
	}
	switch r.Action {
	case "validate":
		return validateProfile(r)
	case "links":
		return convertLinks(r)
	case "composite":
		return composeProfiles(r)
	case "preview", "concord":
		return prepareProfile(r)
	case "cancelStaging":
		concordStaging.cancel()
		return response{}
	case "cachedSelections":
		return migrateSelections(r)
	case "verifyGeo":
		return verifyGeo(r.Directory, r.Operation)
	default:
		return response{"error": "request"}
	}
}

// Never return a parser exception, panic value, path or part of a profile.
func exchangeJSON(data []byte) (reply string) {
	defer func() {
		if recover() != nil {
			reply = `{"error":"profile"}`
		}
	}()
	var r command
	if len(data) > 4<<20 || json.Unmarshal(data, &r) != nil {
		return `{"error":"request"}`
	}
	encoded, err := json.Marshal(run(r))
	if err != nil {
		return `{"error":"response"}`
	}
	return string(encoded)
}
