package main

import (
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"sync"
)

type DeviceConf struct {
	Name          string `json:"name"`
	IP            string `json:"ip"`
	Port          int    `json:"port"`
	Cred          string `json:"cred,omitempty"`
	RemoteCred    string `json:"remoteCred,omitempty"`
	CompanionPort int    `json:"companionPort,omitempty"`
}

type Config struct {
	mu       sync.Mutex
	path     string
	RemoteID string                 `json:"remoteId"`
	Selected string                 `json:"selected"`
	Boost    int                    `json:"boost"` // volume level 0–8 (0 = original sound)
	Devices  map[string]*DeviceConf `json:"devices"`
}

func configDir() string {
	d, err := os.UserConfigDir()
	if err != nil {
		d = "."
	}
	return filepath.Join(d, "ATV Sender")
}

func loadConfig() *Config {
	c := &Config{path: filepath.Join(configDir(), "config.json"), Devices: map[string]*DeviceConf{}}
	if b, err := os.ReadFile(c.path); err == nil {
		json.Unmarshal(b, c)
	}
	if c.Devices == nil {
		c.Devices = map[string]*DeviceConf{}
	}
	if c.RemoteID == "" {
		c.RemoteID = hex.EncodeToString(randBytes(6))
	}
	return c
}

func (c *Config) Save() {
	c.mu.Lock()
	defer c.mu.Unlock()
	os.MkdirAll(filepath.Dir(c.path), 0o700)
	b, _ := json.MarshalIndent(c, "", "  ")
	tmp := c.path + ".tmp"
	if os.WriteFile(tmp, b, 0o600) == nil {
		os.Rename(tmp, c.path)
	}
}

func (c *Config) Dev(id string) *DeviceConf {
	c.mu.Lock()
	defer c.mu.Unlock()
	d := c.Devices[id]
	if d == nil {
		d = &DeviceConf{}
		c.Devices[id] = d
	}
	return d
}
