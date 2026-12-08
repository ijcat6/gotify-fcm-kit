package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	firebase "firebase.google.com/go/v4"
	"firebase.google.com/go/v4/messaging"
	"github.com/gorilla/websocket"
	"google.golang.org/api/option"
)

type Config struct {
	GotifyURL           string
	GotifyClientToken   string
	FirebaseCredentials string
	ListenAddr          string
	TokensFile          string
}

type GotifyMessage struct {
	ID       uint64 `json:"id"`
	AppID    uint64 `json:"appid"`
	Priority int    `json:"priority"`
}

type TokenStore struct {
	mu     sync.RWMutex
	path   string
	tokens map[string]struct{}
}

func NewTokenStore(path string) *TokenStore {
	s := &TokenStore{
		path:   path,
		tokens: make(map[string]struct{}),
	}
	data, err := os.ReadFile(path)
	if err == nil {
		var list []string
		if json.Unmarshal(data, &list) == nil {
			for _, t := range list {
				if t != "" {
					s.tokens[t] = struct{}{}
				}
			}
		}
	}
	log.Printf("[store] loaded %d FCM token(s) from %s", len(s.tokens), path)
	return s
}

func (s *TokenStore) saveLocked() error {
	list := make([]string, 0, len(s.tokens))
	for t := range s.tokens {
		list = append(list, t)
	}
	data, err := json.MarshalIndent(list, "", "  ")
	if err != nil {
		return err
	}
	tmp := s.path + ".tmp"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		return err
	}
	return os.Rename(tmp, s.path)
}

func (s *TokenStore) Add(token string) error {
	token = strings.TrimSpace(token)
	if token == "" {
		return fmt.Errorf("empty token")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, exists := s.tokens[token]; exists {
		return nil
	}
	s.tokens[token] = struct{}{}
	return s.saveLocked()
}

func (s *TokenStore) Remove(token string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, exists := s.tokens[token]; !exists {
		return nil
	}
	delete(s.tokens, token)
	return s.saveLocked()
}

func (s *TokenStore) List() []string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	list := make([]string, 0, len(s.tokens))
	for t := range s.tokens {
		list = append(list, t)
	}
	return list
}

func envOr(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

func buildStreamURL(rawURL string) (string, error) {
	u, err := url.Parse(strings.TrimRight(rawURL, "/"))
	if err != nil {
		return "", err
	}
	switch u.Scheme {
	case "https":
		u.Scheme = "wss"
	case "http":
		u.Scheme = "ws"
	default:
		return "", fmt.Errorf("unsupported scheme: %s", u.Scheme)
	}
	u.Path = strings.TrimRight(u.Path, "/") + "/stream"
	return u.String(), nil
}

func sendWakeSignal(ctx context.Context, fcm *messaging.Client, store *TokenStore, msg GotifyMessage) {
	tokens := store.List()
	if len(tokens) == 0 {
		log.Printf("[fcm] skip wake for msg #%d: no registered devices", msg.ID)
		return
	}

	androidPriority := "normal"
	if msg.Priority >= 4 {
		androidPriority = "high"
	}

	sendCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()

	// 方案 B：仅发送纯 data 静默唤醒包，绝不包含 Notification 字段
	resp, err := fcm.SendEachForMulticast(sendCtx, &messaging.MulticastMessage{
		Tokens: tokens,
		Data: map[string]string{
			"type":       "gotify_wake",
			"message_id": strconv.FormatUint(msg.ID, 10),
			"appid":      strconv.FormatUint(msg.AppID, 10),
			"priority":   strconv.Itoa(msg.Priority),
		},
		Android: &messaging.AndroidConfig{
			Priority: androidPriority,
		},
	})
	if err != nil {
		log.Printf("[fcm] multicast error for msg #%d: %v", msg.ID, err)
		return
	}

	log.Printf("[fcm] wake sent for msg #%d (prio=%d/%s): success=%d failure=%d",
		msg.ID, msg.Priority, androidPriority, resp.SuccessCount, resp.FailureCount)

	for i, r := range resp.Responses {
		if !r.Success {
			if messaging.IsUnregistered(r.Error) {
				log.Printf("[fcm] pruning unregistered token #%d", i)
				_ = store.Remove(tokens[i])
			} else {
				log.Printf("[fcm] token #%d error: %v", i, r.Error)
			}
		}
	}
}

func runStreamLoop(ctx context.Context, cfg Config, fcm *messaging.Client, store *TokenStore) {
	wsURL, err := buildStreamURL(cfg.GotifyURL)
	if err != nil {
		log.Fatalf("[ws] invalid GOTIFY_URL: %v", err)
	}

	backoff := 2 * time.Second
	for {
		select {
		case <-ctx.Done():
			return
		default:
		}

		headers := http.Header{}
		headers.Set("X-Gotify-Key", cfg.GotifyClientToken)

		conn, _, err := websocket.DefaultDialer.DialContext(ctx, wsURL, headers)
		if err != nil {
			log.Printf("[ws] connect failed: %v (retry in %s)", err, backoff)
			select {
			case <-time.After(backoff):
			case <-ctx.Done():
				return
			}
			if backoff < 30*time.Second {
				backoff *= 2
			}
			continue
		}

		log.Printf("[ws] connected to %s", wsURL)
		backoff = 2 * time.Second

		_ = conn.SetReadDeadline(time.Now().Add(90 * time.Second))
		conn.SetPongHandler(func(string) error {
			return conn.SetReadDeadline(time.Now().Add(90 * time.Second))
		})
		conn.SetPingHandler(func(appData string) error {
			_ = conn.SetReadDeadline(time.Now().Add(90 * time.Second))
			return conn.WriteControl(websocket.PongMessage, []byte(appData), time.Now().Add(5*time.Second))
		})

		done := make(chan struct{})
		go func() {
			ticker := time.NewTicker(30 * time.Second)
			defer ticker.Stop()
			for {
				select {
				case <-ticker.C:
					if err := conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second)); err != nil {
						return
					}
				case <-done:
					return
				case <-ctx.Done():
					_ = conn.Close()
					return
				}
			}
		}()

		for {
			_, payload, err := conn.ReadMessage()
			if err != nil {
				log.Printf("[ws] read closed: %v", err)
				break
			}
			_ = conn.SetReadDeadline(time.Now().Add(90 * time.Second))

			var msg GotifyMessage
			if err := json.Unmarshal(payload, &msg); err != nil {
				log.Printf("[ws] invalid json: %v", err)
				continue
			}
			go sendWakeSignal(ctx, fcm, store, msg)
		}

		close(done)
		_ = conn.Close()
	}
}

func main() {
	cfg := Config{
		GotifyURL:           envOr("GOTIFY_URL", ""),
		GotifyClientToken:   envOr("GOTIFY_CLIENT_TOKEN", ""),
		FirebaseCredentials: envOr("FIREBASE_CREDENTIALS", "./firebase-adminsdk.json"),
		ListenAddr:          envOr("LISTEN_ADDR", ":8090"),
		TokensFile:          envOr("TOKENS_FILE", "./fcm_tokens.json"),
	}
	if cfg.GotifyURL == "" || cfg.GotifyClientToken == "" {
		log.Fatal("GOTIFY_URL and GOTIFY_CLIENT_TOKEN are required")
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	app, err := firebase.NewApp(ctx, nil, option.WithCredentialsFile(cfg.FirebaseCredentials))
	if err != nil {
		log.Fatalf("[fcm] init firebase app failed: %v", err)
	}
	fcmClient, err := app.Messaging(ctx)
	if err != nil {
		log.Fatalf("[fcm] init messaging client failed: %v", err)
	}

	store := NewTokenStore(cfg.TokensFile)
	go runStreamLoop(ctx, cfg, fcmClient, store)

	mux := http.NewServeMux()
	authOK := func(r *http.Request) bool {
		return r.Header.Get("X-Gotify-Key") == cfg.GotifyClientToken
	}

	mux.HandleFunc("/register", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		if !authOK(r) {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		var req struct {
			FCMToken string `json:"fcm_token"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil || strings.TrimSpace(req.FCMToken) == "" {
			http.Error(w, "invalid fcm_token", http.StatusBadRequest)
			return
		}
		if err := store.Add(req.FCMToken); err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		log.Printf("[http] registered FCM token (total=%d)", len(store.List()))
		w.WriteHeader(http.StatusNoContent)
	})

	mux.HandleFunc("/unregister", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		if !authOK(r) {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		var req struct {
			FCMToken string `json:"fcm_token"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err == nil && req.FCMToken != "" {
			_ = store.Remove(req.FCMToken)
		}
		w.WriteHeader(http.StatusNoContent)
	})

	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"status":  "ok",
			"devices": len(store.List()),
		})
	})

	srv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}

	
	go func() {
		<-ctx.Done()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdownCtx)
	}()

	log.Printf("[http] gotify-fcm-bridge listening on %s", cfg.ListenAddr)
	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Fatalf("[http] server error: %v", err)
	}
}