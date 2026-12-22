package main

/*
#include <stdint.h>
#include <stdlib.h>
*/
import (
	"C"
	"context"
	"encoding/json"
	"fmt"
	"sync"
	"sync/atomic"
	"syscall"

	olmdns "github.com/fosrl/olm/dns"
	olmpkg "github.com/fosrl/olm/olm"
)
import "time"

// InitOlmConfig represents the JSON configuration for initOlm
type InitOlmConfig struct {
	EnableAPI   bool   `json:"enableAPI"`
	SocketPath  string `json:"socketPath"`
	LogLevel    string `json:"logLevel"`
	Version     string `json:"version"`
	Agent       string `json:"agent"`
	LogFilePath string `json:"logFilePath"`
}

// StartTunnelConfig represents the JSON configuration for startTunnel
type StartTunnelConfig struct {
	Endpoint                string               `json:"endpoint"`
	ID                      string               `json:"id"`
	Secret                  string               `json:"secret"`
	MTU                     int                  `json:"mtu"`
	DNS                     string               `json:"dns"`
	Holepunch               bool                 `json:"holepunch"`
	PingIntervalSeconds     int                  `json:"pingIntervalSeconds"`
	PingTimeoutSeconds      int                  `json:"pingTimeoutSeconds"`
	UserToken               string               `json:"userToken"`
	OrgID                   string               `json:"orgId"`
	UpstreamDNS             []string             `json:"upstreamDNS"`
	OverrideDNS             bool                 `json:"overrideDNS"`
	TunnelDNS               bool                 `json:"tunnelDNS"`
	ExitNodeTakesPrecedence bool                 `json:"exitNodeTakesPrecedence"`
	MatchDomains            []olmdns.MatchDomain `json:"matchDomains"`
	Fingerprint             map[string]any       `json:"fingerprint"`
	Postures                map[string]any       `json:"postures"`

	// GatewaySiteResourceID/GatewaySiteIDs, when set, establish the exit node (gateway) as the
	// tunnel comes up. The resource ID is what olm uses to apply later server-pushed changes
	// to that resource only.
	GatewaySiteResourceID int   `json:"gatewaySiteResourceId"`
	GatewaySiteIDs        []int `json:"gatewaySiteIds"`
}

var (
	tunnelRunning bool
	// tunnelGeneration identifies the current startTunnel call, so a previous
	// tunnel's goroutine finishing late can't mark a newer tunnel as stopped.
	// While tunnelRunning is wrongly false, getNetworkSettings returns "{}" and
	// Android never receives the tunnel's addresses, routes or DNS servers.
	tunnelGeneration uint64
	tunnelMutex      sync.Mutex
	olmContext       context.Context
	olmInstance      *olmpkg.Olm

	// restartRequested is set by olm's OnRestart hook when the server asks
	// the client to restart. Java polls it with takeRestartRequest and answers
	// with restartTunnel, since only the VpnService can establish the new
	// interface olm needs.
	restartRequested atomic.Bool
)

// olmVersionOverride is the version of the github.com/fosrl/olm module this
// library was built against (with any "v" prefix stripped), set via -ldflags
// from go.mod (see Makefile). It's passed to olm as OlmConfig.OlmVersion so
// the server sees the olm version separately from the app's Version. If it
// wasn't set, olm falls back to reading its module version from build info.
var olmVersionOverride string

//export initOlm
func initOlm(configJSON *C.char) *C.char {
	// Initialize OLM logger with current log level
	InitOLMLogger()

	appLogger.Info("Initializing with config")

	// Parse JSON configuration
	configStr := C.GoString(configJSON)
	var config InitOlmConfig
	if err := json.Unmarshal([]byte(configStr), &config); err != nil {
		appLogger.Error("Failed to parse init config JSON: %v", err)
		return C.CString(fmt.Sprintf("Error: Failed to parse config JSON: %v", err))
	}

	// print out the config we got
	appLogger.Debug("Init config: %+v", config)

	// Initialize file logging if path provided. initOlm runs on every connect in
	// the same process, so a file left open by an earlier connect must be closed
	// when log collection has since been turned off.
	if config.LogFilePath != "" {
		InitFileLogger(cstring(config.LogFilePath))
	} else {
		CloseFileLogger()
	}

	// Create context for OLM
	olmContext = context.Background()

	// Create OLM config with values from Swift
	olmConfig := olmpkg.OlmConfig{
		LogLevel:   GetLogLevelString(),
		EnableAPI:  config.EnableAPI,
		SocketPath: config.SocketPath,
		Version:    config.Version,
		Agent:      config.Agent,
		OlmVersion: olmVersionOverride,
		OnRestart: func() {
			appLogger.Info("Server requested a tunnel restart")
			restartRequested.Store(true)
		},
	}

	// Initialize OLM with context and config
	var err error
	olmInstance, err = olmpkg.Init(olmContext, olmConfig)
	if err != nil {
		appLogger.Error("Failed to initialize OLM: %v", err)
		return C.CString(fmt.Sprintf("Error: Failed to initialize OLM: %v", err))
	}

	appLogger.Info("Init completed successfully")
	return C.CString("Init completed successfully")
}

//export startTunnel
func startTunnel(fd C.int, configJSON *C.char) *C.char {
	appLogger.Debug("Starting tunnel")

	tunnelMutex.Lock()
	defer tunnelMutex.Unlock()

	// Check if tunnel is already running
	if tunnelRunning {
		appLogger.Warn("Tunnel is already running")
		return C.CString("Error: Tunnel already running")
	}

	tunnelRunning = true

	// Parse JSON configuration
	configStr := C.GoString(configJSON)
	var config StartTunnelConfig
	if err := json.Unmarshal([]byte(configStr), &config); err != nil {
		appLogger.Error("Failed to parse tunnel config JSON: %v", err)
		tunnelRunning = false
		return C.CString(fmt.Sprintf("Error: Failed to parse config JSON: %v", err))
	}

	// Create OLM Config with tunnel parameters
	olmConfig := olmpkg.TunnelConfig{
		Endpoint:                          config.Endpoint,
		ID:                                config.ID,
		Secret:                            config.Secret,
		MTU:                               config.MTU,
		DNS:                               config.DNS,
		Holepunch:                         config.Holepunch,
		PingIntervalDuration:              time.Duration(config.PingIntervalSeconds) * time.Second,
		PingTimeoutDuration:               time.Duration(config.PingTimeoutSeconds) * time.Second,
		FileDescriptorTun:                 uint32(fd),
		UserToken:                         config.UserToken,
		OverrideDNS:                       config.OverrideDNS,
		TunnelDNS:                         config.TunnelDNS,
		DisableRoutesAndAliasesOnExitNode: config.ExitNodeTakesPrecedence,
		UpstreamDNS:                       config.UpstreamDNS,
		MatchDomains:                      config.MatchDomains,
		OrgID:                             config.OrgID,
		InitialFingerprint:                config.Fingerprint,
		InitialPostures:                   config.Postures,

		GatewaySiteResourceId: config.GatewaySiteResourceID,
		GatewaySiteIds:        config.GatewaySiteIDs,
	}

	// print the config for debugging
	appLogger.Debug("Tunnel config: %+v", olmConfig)

	if err := olmInstance.StartApi(); err != nil {
		appLogger.Error("Failed to start API: %v", err)
		tunnelRunning = false
		return C.CString(fmt.Sprintf("Error: Failed to start API: %v", err))
	}

	// A restart request left over from a previous tunnel does not apply.
	restartRequested.Store(false)

	// Start OLM tunnel with config
	appLogger.Info("Starting OLM tunnel...")
	runTunnelLocked(olmConfig)

	appLogger.Debug("Start tunnel completed successfully")
	return C.CString("Tunnel started")
}

// runTunnelLocked starts olm's tunnel on its own goroutine as a new
// generation. Must be called with tunnelMutex held.
func runTunnelLocked(config olmpkg.TunnelConfig) {
	tunnelGeneration++
	generation := tunnelGeneration
	go func() {
		olmInstance.StartTunnel(config)
		appLogger.Info("OLM tunnel stopped")

		// Update tunnel state when OLM stops, unless a newer tunnel has
		// already been started in the meantime.
		tunnelMutex.Lock()
		if tunnelGeneration == generation {
			tunnelRunning = false
		}
		tunnelMutex.Unlock()
	}()
}

// takeRestartRequest reports whether the server asked for a restart since
// the last call, and clears the request.
//
//export takeRestartRequest
func takeRestartRequest() C.int {
	if restartRequested.Swap(false) {
		return 1
	}
	return 0
}

// restartTunnel stops olm and starts it again on fd, a freshly established
// VpnService interface. olm takes ownership of fd, including on error.
//
//export restartTunnel
func restartTunnel(fd C.int) *C.char {
	tunnelMutex.Lock()
	defer tunnelMutex.Unlock()

	if !tunnelRunning || olmInstance == nil {
		_ = syscall.Close(int(fd))
		appLogger.Warn("Ignoring restart: tunnel is not running")
		return C.CString("Error: Tunnel not running")
	}

	appLogger.Info("Restarting tunnel at the server's request")

	// Read before stopping: StopTunnel clears the gateway status it uses.
	config := olmInstance.RestartTunnelConfig(uint32(fd))

	if err := olmInstance.StopTunnel(); err != nil {
		appLogger.Error("Failed to stop tunnel for restart: %v", err)
	}

	runTunnelLocked(config)

	return C.CString("Tunnel restarted")
}

//export addDevice
func addDevice(fd C.int) *C.char {
	fdOwnedByOlm := false
	defer func() {
		if !fdOwnedByOlm {
			_ = syscall.Close(int(fd))
		}
	}()

	if olmInstance == nil {
		appLogger.Error("OLM instance not initialized")
		return C.CString("Error: OLM instance not initialized")
	}
	// call AddDevice with the file descriptor as a uint32
	err := olmInstance.AddDevice(uint32(fd))
	if err != nil {
		appLogger.Error("Failed to add device: %v", err)
		return C.CString(fmt.Sprintf("Error: Failed to add device: %v", err))
	}
	fdOwnedByOlm = true
	return C.CString("Device added successfully")
}

//export stopTunnel
func stopTunnel() *C.char {
	appLogger.Debug("Stopping tunnel")

	tunnelMutex.Lock()
	defer tunnelMutex.Unlock()

	// Check if tunnel is not running
	if !tunnelRunning {
		appLogger.Warn("Tunnel is not running")
		return C.CString("Error: Tunnel not running")
	}

	// Stop OLM tunnel
	if olmInstance != nil {
		if err := olmInstance.StopTunnel(); err != nil {
			appLogger.Error("Failed to stop tunnel: %v", err)
		}
		if err := olmInstance.StopApi(); err != nil {
			appLogger.Error("Failed to stop API: %v", err)
		}
	}

	tunnelRunning = false
	appLogger.Debug("Tunnel stopped successfully")
	return C.CString("Tunnel stopped")
}

// getNetworkSettingsVersion returns the current network settings version number
//
//export getNetworkSettingsVersion
func getNetworkSettingsVersion() C.long {
	tunnelMutex.Lock()
	running := tunnelRunning
	tunnelMutex.Unlock()

	if !running {
		return C.long(0)
	}

	incrementor := olmpkg.GetNetworkSettingsIncrementor()
	return C.long(incrementor)
}

// getNetworkSettings returns the current network settings as a JSON string
//
//export getNetworkSettings
func getNetworkSettings() *C.char {
	tunnelMutex.Lock()
	running := tunnelRunning
	tunnelMutex.Unlock()

	if !running {
		return C.CString("{}")
	}

	settingsJSON, err := olmpkg.GetNetworkSettingsJSON()
	if err != nil {
		appLogger.Error("Failed to get network settings JSON: %v", err)
		return C.CString("{}")
	}

	return C.CString(settingsJSON)
}

//export setPowerMode
func setPowerMode(mode *C.char) *C.char {
	modeStr := C.GoString(mode)
	appLogger.Info("Setting power mode to: %s", modeStr)

	if olmInstance == nil {
		appLogger.Error("OLM instance not initialized")
		return C.CString("Error: OLM instance not initialized")
	}

	if err := olmInstance.SetPowerMode(modeStr); err != nil {
		appLogger.Error("Failed to set power mode: %v", err)
		return C.CString(fmt.Sprintf("Error: %v", err))
	}

	appLogger.Info("Power mode set to: %s", modeStr)
	return C.CString("Power mode set successfully")
}

// setSystemDNS reports DNS servers observed by the Android app (via
// ConnectivityManager, since olm cannot read the OS's DNS configuration
// itself on this platform). serversJSON is a JSON array of "host:port"
// strings, e.g. ["192.168.1.1:53"].
//
//export setSystemDNS
func setSystemDNS(serversJSON *C.char) *C.char {
	if olmInstance == nil {
		appLogger.Error("OLM instance not initialized")
		return C.CString("Error: OLM instance not initialized")
	}

	var servers []string
	if err := json.Unmarshal([]byte(C.GoString(serversJSON)), &servers); err != nil {
		appLogger.Error("Failed to parse system DNS JSON: %v", err)
		return C.CString(fmt.Sprintf("Error: Failed to parse system DNS JSON: %v", err))
	}

	olmInstance.SetSystemDNS(servers)
	return C.CString("System DNS updated")
}

// networkChanged tells olm that Android replaced the underlying network (for
// example Wi-Fi by mobile data). olm then rebinds its UDP socket and hole
// punches right away, so the server and sites learn the new public endpoint
// without waiting for WireGuard handshakes and hole punches to time out.
//
//export networkChanged
func networkChanged() *C.char {
	if olmInstance == nil {
		return C.CString("Error: OLM instance not initialized")
	}
	appLogger.Info("Underlying network changed, rebinding socket")
	if err := olmInstance.RebindSocket(); err != nil {
		appLogger.Error("Rebind after network change failed: %v", err)
		return C.CString(fmt.Sprintf("Error: %v", err))
	}
	return C.CString("Socket rebound")
}

// We need an entry point; it's ok for this to be empty
func main() {}
