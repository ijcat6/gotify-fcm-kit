package main

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/gorilla/websocket"
)

const (
	fcmScope        = "https://www.googleapis.com/auth/firebase.messaging"
	defaultTokenURI = "https://oauth2.googleapis.com/token"
	maxStoredTokens = 64
	maxTokenLen     = 512
	maxHTTPBody     = 4096
	maxWSMessage    = 2 << 20 // 2 MiB
)

var (
	errInvalidToken = errors.New("invalid fcm_token")
	errStoreFull    = errors.New("token store capacity reached")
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

// ---------- 设备 Token 持久化存储 ----------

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
	if data, err := os.ReadFile(path); err == nil {
		var list []string
		if json.Unmarshal(data, &list) == nil {
			for _, t := range list {
				t = strings.TrimSpace(t)
				if t != "" && len(t) <= maxTokenLen && len(s.tokens) < maxStoredTokens {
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

func (s *TokenStore) Add(token string) (bool, error) {
	token = strings.TrimSpace(token)
	if token == "" || len(token) > maxTokenLen {
		return false, errInvalidToken
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, exists := s.tokens[token]; exists {
		return false, nil
	}
	if len(s.tokens) >= maxStoredTokens {
		return false, errStoreFull
	}
	s.tokens[token] = struct{}{}
	return true, s.saveLocked()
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
	if len(s.tokens) == 0 {
		return nil
	}
	list := make([]string, 0, len(s.tokens))
	for t := range s.tokens {
		list = append(list, t)
	}
	return list
}

func (s *TokenStore) Count() int {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return len(s.tokens)
}

// ---------- 零 SDK 纯标准库 FCM HTTP v1 客户端 ----------

type serviceAccount struct {
	ProjectID   string `json:"project_id"`
	ClientEmail string `json:"client_email"`
	PrivateKey  string `json:"private_key"`
	TokenURI    string `json:"token_uri"`
}

type FCMClient struct {
	projectID   string
	clientEmail string
	tokenURI    string
	privKey     *rsa.PrivateKey
	httpClient  *http.Client
	endpoint    string

	tokenMu     sync.Mutex
	accessToken string
	tokenExpiry time.Time
}

func NewFCMClient(credPath string) (*FCMClient, error) {
	raw, err := os.ReadFile(credPath)
	if err != nil {
		return nil, fmt.Errorf("read credentials: %w", err)
	}
	var sa serviceAccount
	if err := json.Unmarshal(raw, &sa); err != nil {
		return nil, fmt.Errorf("parse credentials json: %w", err)
	}
	if sa.ProjectID == "" || sa.ClientEmail == "" || sa.PrivateKey == "" {
		return nil, errors.New("credentials missing project_id, client_email or private_key")
	}
	if sa.TokenURI == "" {
		sa.TokenURI = defaultTokenURI
	}

	privKey, err := parseRSAPrivateKey(sa.PrivateKey)
	if err != nil {
		return nil, fmt.Errorf("parse private key: %w", err)
	}

	transport := &http.Transport{
		Proxy: http.ProxyFromEnvironment,
		DialContext: (&net.Dialer{
			Timeout:   8 * time.Second,
			KeepAlive: 30 * time.Second,
		}).DialContext,
		ForceAttemptHTTP2:     true,
		MaxIdleConns:          4,
		MaxIdleConnsPerHost:   2,
		IdleConnTimeout:       30 * time.Second,
		TLSHandshakeTimeout:   10 * time.Second,
		ExpectContinueTimeout: 1 * time.Second,
	}

	return &FCMClient{
		projectID:   sa.ProjectID,
		clientEmail: sa.ClientEmail,
		tokenURI:    sa.TokenURI,
		privKey:     privKey,
		httpClient:  &http.Client{Transport: transport},
		endpoint:    fmt.Sprintf("https://fcm.googleapis.com/v1/projects/%s/messages:send", sa.ProjectID),
	}, nil
}

func parseRSAPrivateKey(pemStr string) (*rsa.PrivateKey, error) {
	block, _ := pem.Decode([]byte(pemStr))
	if block == nil {
		return nil, errors.New("invalid PEM block")
	}
	if key, err := x509.ParsePKCS8PrivateKey(block.Bytes); err == nil {
		if rsaKey, ok := key.(*rsa.PrivateKey); ok {
			return rsaKey, nil
		}
		return nil, errors.New("PKCS8 key is not RSA")
	}
	return x509.ParsePKCS1PrivateKey(block.Bytes)
}

func (f *FCMClient) CloseIdleConnections() {
	f.httpClient.CloseIdleConnections()
}

func (f *FCMClient) signJWT(now time.Time) (string, error) {
	const headerB64 = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9" // {"alg":"RS256","typ":"JWT"}
	claims, err := json.Marshal(struct {
		Iss   string `json:"iss"`
		Scope string `json:"scope"`
		Aud   string `json:"aud"`
		Iat   int64  `json:"iat"`
		Exp   int64  `json:"exp"`
	}{
		Iss:   f.clientEmail,
		Scope: fcmScope,
		Aud:   f.tokenURI,
		Iat:   now.Unix(),
		Exp:   now.Add(time.Hour).Unix(),
	})
	if err != nil {
		return "", err
	}
	signingInput := headerB64 + "." + base64.RawURLEncoding.EncodeToString(claims)
	digest := sha256.Sum256([]byte(signingInput))
	sig, err := rsa.SignPKCS1v15(rand.Reader, f.privKey, crypto.SHA256, digest[:])
	if err != nil {
		return "", err
	}
	return signingInput + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

func (f *FCMClient) getAccessToken(ctx context.Context) (string, error) {
	f.tokenMu.Lock()
	defer f.tokenMu.Unlock()

	if f.accessToken != "" && time.Now().Before(f.tokenExpiry) {
		return f.accessToken, nil
	}

	now := time.Now()
	assertion, err := f.signJWT(now)
	if err != nil {
		return "", err
	}

	form := url.Values{}
	form.Set("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
	form.Set("assertion", assertion)

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, f.tokenURI, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")

	resp, err := f.httpClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()

	body, err := io.ReadAll(io.LimitReader(resp.Body, 8192))
	if err != nil {
		return "", err
	}
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("oauth2 HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}

	var tr struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if err := json.Unmarshal(body, &tr); err != nil || tr.AccessToken == "" {
		return "", errors.New("invalid oauth2 response")
	}

	ttl := time.Duration(tr.ExpiresIn) * time.Second
	if ttl > 2*time.Minute {
		ttl -= 2 * time.Minute
	} else {
		ttl = 30 * time.Second
	}
	f.accessToken = tr.AccessToken
	f.tokenExpiry = now.Add(ttl)
	return f.accessToken, nil
}

func (f *FCMClient) invalidateToken(failed string) {
	f.tokenMu.Lock()
	if f.accessToken == failed {
		f.accessToken = ""
		f.tokenExpiry = time.Time{}
	}
	f.tokenMu.Unlock()
}

type fcmErrorResp struct {
	Error struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Status  string `json:"status"`
		Details []struct {
			ErrorCode string `json:"errorCode"`
		} `json:"details"`
	} `json:"error"`
}

// sendToDevice 发送单条纯 data 静默唤醒包（带 collapse_key 折叠离线消息，401 自动刷新令牌重试）
func (f *FCMClient) sendToDevice(ctx context.Context, deviceToken string, data map[string]string, androidPriority string) (unregistered bool, err error) {
	payload, err := json.Marshal(map[string]any{
		"message": map[string]any{
			"token": deviceToken,
			"data":  data,
			"android": map[string]string{
				"priority":     androidPriority,
				"collapse_key": "gotify_wake",
				"ttl":          "86400s",
			},
		},
	})
	if err != nil {
		return false, err
	}

	for attempt := 0; attempt < 2; attempt++ {
		accessToken, err := f.getAccessToken(ctx)
		if err != nil {
			return false, err
		}

		req, err := http.NewRequestWithContext(ctx, http.MethodPost, f.endpoint, bytes.NewReader(payload))
		if err != nil {
			return false, err
		}
		req.Header.Set("Authorization", "Bearer "+accessToken)
		req.Header.Set("Content-Type", "application/json; charset=utf-8")

		resp, err := f.httpClient.Do(req)
		if err != nil {
			return false, err
		}
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
		resp.Body.Close()

		if resp.StatusCode == http.StatusOK {
			return false, nil
		}
		if resp.StatusCode == http.StatusUnauthorized && attempt == 0 {
			f.invalidateToken(accessToken)
			continue
		}

		var errResp fcmErrorResp
		if json.Unmarshal(body, &errResp) == nil {
			for _, d := range errResp.Error.Details {
				if d.ErrorCode == "UNREGISTERED" {
					return true, errors.New("UNREGISTERED")
				}
			}
			if resp.StatusCode == http.StatusNotFound && errResp.Error.Status == "NOT_FOUND" {
				return true, errors.New("NOT_FOUND")
			}
			if errResp.Error.Message != "" {
				return false, fmt.Errorf("HTTP %d (%s): %s", resp.StatusCode, errResp.Error.Status, errResp.Error.Message)
			}
		}
		return false, fmt.Errorf("HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return false, errors.New("oauth2 retry exhausted")
}

// ---------- 单协程突发合并唤醒队列 ----------

type WakeDispatcher struct {
	fcm      *FCMClient
	store    *TokenStore
	mu       sync.Mutex
	pending  *GotifyMessage
	merged   int
	notifyCh chan struct{}
}

func NewWakeDispatcher(fcm *FCMClient, store *TokenStore) *WakeDispatcher {
	return &WakeDispatcher{
		fcm:      fcm,
		store:    store,
		notifyCh: make(chan struct{}, 1),
	}
}

func (d *WakeDispatcher) Enqueue(msg GotifyMessage) {
	d.mu.Lock()
	if d.pending == nil {
		m := msg
		d.pending = &m
		d.merged = 1
	} else {
		if msg.ID > d.pending.ID {
			d.pending.ID = msg.ID
			d.pending.AppID = msg.AppID
		}
		if msg.Priority > d.pending.Priority {
			d.pending.Priority = msg.Priority
		}
		d.merged++
	}
	d.mu.Unlock()

	select {
	case d.notifyCh <- struct{}{}:
	default:
	}
}

func (d *WakeDispatcher) Run(ctx context.Context) {
	for {
		select {
		case <-ctx.Done():
			return
		case <-d.notifyCh:
			for {
				d.mu.Lock()
				if d.pending == nil {
					d.mu.Unlock()
					break
				}
				msg := *d.pending
				count := d.merged
				d.pending = nil
				d.merged = 0
				d.mu.Unlock()

				d.dispatch(ctx, msg, count)
				if ctx.Err() != nil {
					return
				}
			}
		}
	}
}

func (d *WakeDispatcher) dispatch(ctx context.Context, msg GotifyMessage, count int) {
	tokens := d.store.List()
	if len(tokens) == 0 {
		log.Printf("[fcm] skip wake for msg #%d: no registered devices", msg.ID)
		return
	}

	androidPriority := "NORMAL"
	if msg.Priority >= 4 {
		androidPriority = "HIGH"
	}

	data := map[string]string{
		"type":       "gotify_wake",
		"message_id": strconv.FormatUint(msg.ID, 10),
		"appid":      strconv.FormatUint(msg.AppID, 10),
		"priority":   strconv.Itoa(msg.Priority),
	}

	var okCount, failCount int
	for i, token := range tokens {
		sendCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
		unregistered, err := d.fcm.sendToDevice(sendCtx, token, data, androidPriority)
		cancel()

		if err == nil {
			okCount++
			continue
		}
		failCount++
		if unregistered {
			log.Printf("[fcm] pruning unregistered token #%d", i)
			_ = d.store.Remove(token)
		} else {
			log.Printf("[fcm] token #%d error: %v", i, err)
		}
	}

	if count > 1 {
		log.Printf("[fcm] wake sent for msg #%d (merged=%d prio=%d/%s): success=%d failure=%d",
			msg.ID, count, msg.Priority, androidPriority, okCount, failCount)
	} else {
		log.Printf("[fcm] wake sent for msg #%d (prio=%d/%s): success=%d failure=%d",
			msg.ID, msg.Priority, androidPriority, okCount, failCount)
	}
}

// ---------- Gotify WebSocket 监听循环 ----------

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

func waitBackoff(ctx context.Context, d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-timer.C:
		return true
	case <-ctx.Done():
		return false
	}
}

func runStreamLoop(ctx context.Context, cfg Config, dispatcher *WakeDispatcher, connected *atomic.Bool) {
	wsURL, err := buildStreamURL(cfg.GotifyURL)
	if err != nil {
		log.Fatalf("[ws] invalid GOTIFY_URL: %v", err)
	}

	dialer := websocket.Dialer{
		Proxy:            http.ProxyFromEnvironment,
		HandshakeTimeout: 10 * time.Second,
		ReadBufferSize:   4096,
		WriteBufferSize:  1024,
	}

	headers := http.Header{}
	headers.Set("X-Gotify-Key", cfg.GotifyClientToken)

	backoff := 2 * time.Second
	for {
		if ctx.Err() != nil {
			return
		}

		conn, _, err := dialer.DialContext(ctx, wsURL, headers)
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			log.Printf("[ws] connect failed: %v (retry in %s)", err, backoff)
			if !waitBackoff(ctx, backoff) {
				return
			}
			if backoff < 30*time.Second {
				backoff *= 2
			}
			continue
		}

		connected.Store(true)
		connStart := time.Now()
		log.Printf("[ws] connected to %s", wsURL)

		conn.SetReadLimit(maxWSMessage)
		_ = conn.SetReadDeadline(time.Now().Add(90 * time.Second))
		conn.SetPongHandler(func(string) error {
			return conn.SetReadDeadline(time.Now().Add(90 * time.Second))
		})
		conn.SetPingHandler(func(appData string) error {
			_ = conn.SetReadDeadline(time.Now().Add(90 * time.Second))
			return conn.WriteControl(websocket.PongMessage, []byte(appData), time.Now().Add(5*time.Second))
		})

		pingStop := make(chan struct{})
		var pingWG sync.WaitGroup
		pingWG.Add(1)
		go func() {
			defer pingWG.Done()
			ticker := time.NewTicker(30 * time.Second)
			defer ticker.Stop()
			for {
				select {
				case <-ticker.C:
					if err := conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second)); err != nil {
						return
					}
				case <-pingStop:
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
				if ctx.Err() == nil {
					log.Printf("[ws] read closed: %v", err)
				}
				break
			}
			_ = conn.SetReadDeadline(time.Now().Add(90 * time.Second))

			var msg GotifyMessage
			if err := json.Unmarshal(payload, &msg); err != nil {
				log.Printf("[ws] invalid json: %v", err)
				continue
			}
			dispatcher.Enqueue(msg)
		}

		connected.Store(false)
		close(pingStop)
		_ = conn.Close()
		pingWG.Wait()

		if ctx.Err() != nil {
			return
		}
		if time.Since(connStart) > 10*time.Second {
			backoff = 2 * time.Second
		}
		if !waitBackoff(ctx, backoff) {
			return
		}
		if backoff < 30*time.Second {
			backoff *= 2
		}
	}
}

// ---------- 入口与 HTTP 服务 ----------

func envOr(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

func constantTimeAuth(provided, expected string) bool {
	return subtle.ConstantTimeCompare([]byte(provided), []byte(expected)) == 1
}

func main() {
	cfg := Config{
		GotifyURL:           envOr("GOTIFY_URL", ""),
		GotifyClientToken:   envOr("GOTIFY_CLIENT_TOKEN", ""),
		FirebaseCredentials: envOr("FIREBASE_CREDENTIALS", "./firebase-adminsdk.json"),
		ListenAddr:          envOr("LISTEN_ADDR", "127.0.0.1:8834"),
		TokensFile:          envOr("TOKENS_FILE", "./fcm_tokens.json"),
	}
	if cfg.GotifyURL == "" || cfg.GotifyClientToken == "" {
		log.Fatal("GOTIFY_URL and GOTIFY_CLIENT_TOKEN are required")
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	fcmClient, err := NewFCMClient(cfg.FirebaseCredentials)
	if err != nil {
		log.Fatalf("[fcm] init failed: %v", err)
	}
	defer fcmClient.CloseIdleConnections()

	store := NewTokenStore(cfg.TokensFile)
	dispatcher := NewWakeDispatcher(fcmClient, store)

	var wsConnected atomic.Bool
	var wg sync.WaitGroup

	wg.Add(2)
	go func() {
		defer wg.Done()
		dispatcher.Run(ctx)
	}()
	go func() {
		defer wg.Done()
		runStreamLoop(ctx, cfg, dispatcher, &wsConnected)
	}()

	mux := http.NewServeMux()
	handleTokenOp := func(w http.ResponseWriter, r *http.Request, register bool) {
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		if !constantTimeAuth(r.Header.Get("X-Gotify-Key"), cfg.GotifyClientToken) {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		r.Body = http.MaxBytesReader(w, r.Body, maxHTTPBody)
		var req struct {
			FCMToken string `json:"fcm_token"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			http.Error(w, "invalid json", http.StatusBadRequest)
			return
		}
		if register {
			added, err := store.Add(req.FCMToken)
			if err != nil {
				if errors.Is(err, errInvalidToken) || errors.Is(err, errStoreFull) {
					http.Error(w, err.Error(), http.StatusBadRequest)
				} else {
					log.Printf("[store] save error: %v", err)
					http.Error(w, "failed to persist token", http.StatusInternalServerError)
				}
				return
			}
			if added {
				log.Printf("[http] registered new FCM token (total=%d)", store.Count())
			}
		} else if req.FCMToken != "" {
			if err := store.Remove(req.FCMToken); err != nil {
				log.Printf("[store] remove error: %v", err)
				http.Error(w, "failed to remove token", http.StatusInternalServerError)
				return
			}
		}
		w.WriteHeader(http.StatusNoContent)
	}

	mux.HandleFunc("/register", func(w http.ResponseWriter, r *http.Request) {
		handleTokenOp(w, r, true)
	})
	mux.HandleFunc("/unregister", func(w http.ResponseWriter, r *http.Request) {
		handleTokenOp(w, r, false)
	})
	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"status":       "ok",
			"devices":      store.Count(),
			"ws_connected": wsConnected.Load(),
		})
	})

	srv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      10 * time.Second,
		IdleTimeout:       30 * time.Second,
		MaxHeaderBytes:    8192,
	}

	go func() {
		<-ctx.Done()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdownCtx)
	}()

	log.Printf("[http] gotify-fcm-bridge listening on %s (project=%s)", cfg.ListenAddr, fcmClient.projectID)
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatalf("[http] server error: %v", err)
	}

	wg.Wait()
	log.Printf("[main] shutdown complete")
}