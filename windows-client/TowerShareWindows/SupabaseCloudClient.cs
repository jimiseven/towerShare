using System;
using System.IO;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace TowerShareWindows
{
    public sealed class CloudAuthSession
    {
        public string AccessToken { get; set; } = string.Empty;
        public string RefreshToken { get; set; } = string.Empty;
        public string UserId { get; set; } = string.Empty;
        public long ExpiresAtUnix { get; set; }
    }

    /// <summary>
    /// Cliente Supabase ligero sin dependencias externas (HttpClient + ClientWebSocket + System.Text.Json).
    /// Permite que el mismo TowerShareWindows.exe portable funcione también en PCs sin Bluetooth.
    /// </summary>
    public sealed class SupabaseCloudClient : IDisposable
    {
        private const string InternalEmailDomain = "ts.local";

        private readonly HttpClient _http = new()
        {
            Timeout = TimeSpan.FromSeconds(10)
        };
        private readonly SemaphoreSlim _wsSendLock = new(1, 1);

        private ClientWebSocket? _ws;
        private CancellationTokenSource? _wsCts;
        private string _channelTopic = string.Empty;
        private int _refCounter = 1;
        private bool _isJoined;
        private bool _isDisposed;

        private long _lastProcessedEpochMs;
        private string _lastReceivedText = string.Empty;

        public string SupabaseUrl { get; private set; } = string.Empty;
        public string AnonKey { get; private set; } = string.Empty;
        public CloudAuthSession? Session { get; private set; }
        public ConnectionState State { get; private set; } = ConnectionState.Disconnected;

        public event Action<ConnectionState, string?>? StateChanged;
        public event Action<string>? MessageReceived;
        public event Action<CloudAuthSession>? SessionUpdated;
        public event Action<string>? LogMessage;

        public static string NormalizeEmail(string rawUser)
        {
            string clean = rawUser.Trim().ToLowerInvariant();
            return clean.Contains('@') ? clean : $"{clean}@{InternalEmailDomain}";
        }

        public void Configure(string url, string anonKey, CloudAuthSession? existingSession)
        {
            SupabaseUrl = url.Trim().TrimEnd('/');
            AnonKey = anonKey.Trim();
            Session = existingSession;
        }

        public async Task<CloudAuthSession> LoginAsync(string url, string anonKey, string username, string password)
        {
            SupabaseUrl = url.Trim().TrimEnd('/');
            AnonKey = anonKey.Trim();

            string email = NormalizeEmail(username);
            var body = JsonSerializer.Serialize(new { email, password });

            using var req = new HttpRequestMessage(HttpMethod.Post, $"{SupabaseUrl}/auth/v1/token?grant_type=password");
            req.Headers.Add("apikey", AnonKey);
            req.Content = new StringContent(body, Encoding.UTF8, "application/json");

            using var resp = await _http.SendAsync(req);
            string json = await resp.Content.ReadAsStringAsync();
            if (!resp.IsSuccessStatusCode)
            {
                throw new InvalidOperationException($"Error de acceso ({(int)resp.StatusCode}). Verifica credenciales.");
            }

            var parsed = ParseAuthResponse(json);
            Session = parsed;
            SessionUpdated?.Invoke(parsed);
            return parsed;
        }

        public async Task<CloudAuthSession?> EnsureFreshSessionAsync()
        {
            var current = Session;
            if (current == null || string.IsNullOrEmpty(current.AccessToken) || string.IsNullOrEmpty(SupabaseUrl))
                return null;

            long nowUnix = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            if (current.ExpiresAtUnix > 0 && current.ExpiresAtUnix - nowUnix > 120)
                return current;

            if (string.IsNullOrEmpty(current.RefreshToken))
                return current;

            try
            {
                var body = JsonSerializer.Serialize(new { refresh_token = current.RefreshToken });
                using var req = new HttpRequestMessage(HttpMethod.Post, $"{SupabaseUrl}/auth/v1/token?grant_type=refresh_token");
                req.Headers.Add("apikey", AnonKey);
                req.Content = new StringContent(body, Encoding.UTF8, "application/json");

                using var resp = await _http.SendAsync(req);
                if (!resp.IsSuccessStatusCode) return current;

                string json = await resp.Content.ReadAsStringAsync();
                var refreshed = ParseAuthResponse(json);
                Session = refreshed;
                SessionUpdated?.Invoke(refreshed);

                if (_isJoined && _ws?.State == WebSocketState.Open)
                {
                    _ = SendWsJsonAsync(new
                    {
                        topic = _channelTopic,
                        @event = "access_token",
                        payload = new { access_token = refreshed.AccessToken },
                        @ref = NextRef()
                    }, _wsCts?.Token ?? CancellationToken.None);
                }

                return refreshed;
            }
            catch
            {
                return current;
            }
        }

        public async Task ConnectAsync()
        {
            Disconnect();

            var session = await EnsureFreshSessionAsync();
            if (session == null || string.IsNullOrEmpty(session.AccessToken) || string.IsNullOrEmpty(session.UserId))
            {
                throw new InvalidOperationException("Inicia sesión en Modo Nube primero.");
            }

            SetState(ConnectionState.Connecting, "Supabase");
            var cts = new CancellationTokenSource();
            _wsCts = cts;
            var ct = cts.Token;

            string wsBase = SupabaseUrl.StartsWith("https://", StringComparison.OrdinalIgnoreCase)
                ? "wss://" + SupabaseUrl.Substring("https://".Length)
                : SupabaseUrl.Replace("http://", "ws://", StringComparison.OrdinalIgnoreCase);

            var uri = new Uri($"{wsBase}/realtime/v1/websocket?apikey={Uri.EscapeDataString(AnonKey)}&vsn=1.0.0");
            var ws = new ClientWebSocket();
            ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(15);
            _ws = ws;

            try
            {
                await ws.ConnectAsync(uri, ct);

                _channelTopic = $"realtime:clipboard-sync-{session.UserId}";
                string joinRef = NextRef();

                await SendWsJsonAsync(new
                {
                    topic = _channelTopic,
                    @event = "phx_join",
                    payload = new
                    {
                        config = new
                        {
                            broadcast = new { ack = false, self = false },
                            presence = new { key = "" },
                            postgres_changes = new[]
                            {
                                new
                                {
                                    @event = "*",
                                    schema = "public",
                                    table = "clipboard_sync",
                                    filter = $"user_id=eq.{session.UserId}"
                                }
                            }
                        },
                        access_token = session.AccessToken
                    },
                    @ref = joinRef,
                    join_ref = joinRef
                }, ct);

                _ = Task.Run(() => ReceiveLoopAsync(ws, ct), ct);
                _ = Task.Run(() => HeartbeatLoopAsync(ws, ct), ct);
            }
            catch (Exception ex)
            {
                Log($"Error conectando Nube: {ex.Message}");
                Disconnect();
                throw;
            }
        }

        public async Task<bool> SendClipboardAsync(string text)
        {
            if (string.IsNullOrWhiteSpace(text)) return false;

            var session = await EnsureFreshSessionAsync();
            if (session == null || string.IsNullOrEmpty(session.AccessToken) || string.IsNullOrEmpty(session.UserId))
                return false;

            string nowIso = DateTimeOffset.UtcNow.ToString("O");
            var broadcastPayload = new
            {
                content = text,
                source_device = "windows",
                updated_at = nowIso
            };

            // Vía rápida 1: Broadcast en RAM por WebSocket abierto (~1 ms local)
            Task broadcastTask = SendBroadcastFastAsync(session, broadcastPayload);

            // Vía 2 (en paralelo): UPSERT REST de respaldo en PostgreSQL
            Task<bool> upsertTask = UpsertRowAsync(session, text, nowIso);

            await Task.WhenAll(broadcastTask, upsertTask);
            bool ok = upsertTask.Result;
            if (ok)
            {
                Log($"[Nube -> Celular] ({text.Length} chars)");
            }
            return ok;
        }

        private async Task SendBroadcastFastAsync(CloudAuthSession session, object clipPayload)
        {
            try
            {
                if (_isJoined && _ws?.State == WebSocketState.Open)
                {
                    await SendWsJsonAsync(new
                    {
                        topic = _channelTopic,
                        @event = "broadcast",
                        payload = new
                        {
                            type = "broadcast",
                            @event = "clip",
                            payload = clipPayload
                        },
                        @ref = NextRef()
                    }, CancellationToken.None);
                    return;
                }

                // Fallback REST broadcast si el socket está reconectándose
                string body = JsonSerializer.Serialize(new
                {
                    messages = new[]
                    {
                        new
                        {
                            topic = $"clipboard-sync-{session.UserId}",
                            @event = "clip",
                            payload = clipPayload
                        }
                    }
                });

                using var req = new HttpRequestMessage(HttpMethod.Post, $"{SupabaseUrl}/realtime/v1/api/broadcast");
                req.Headers.Add("apikey", AnonKey);
                req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", session.AccessToken);
                req.Content = new StringContent(body, Encoding.UTF8, "application/json");
                using var _ = await _http.SendAsync(req);
            }
            catch
            {
            }
        }

        private async Task<bool> UpsertRowAsync(CloudAuthSession session, string text, string updatedAtIso)
        {
            try
            {
                string body = JsonSerializer.Serialize(new
                {
                    user_id = session.UserId,
                    content = text,
                    source_device = "windows",
                    updated_at = updatedAtIso
                });

                using var req = new HttpRequestMessage(HttpMethod.Post, $"{SupabaseUrl}/rest/v1/clipboard_sync?on_conflict=user_id");
                req.Headers.Add("apikey", AnonKey);
                req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", session.AccessToken);
                req.Headers.Add("Prefer", "resolution=merge-duplicates,return=minimal");
                req.Content = new StringContent(body, Encoding.UTF8, "application/json");

                using var resp = await _http.SendAsync(req);
                return resp.IsSuccessStatusCode;
            }
            catch
            {
                return false;
            }
        }

        private async Task HeartbeatLoopAsync(ClientWebSocket ws, CancellationToken ct)
        {
            try
            {
                while (!ct.IsCancellationRequested && ws.State == WebSocketState.Open)
                {
                    await Task.Delay(25000, ct);
                    if (ws.State != WebSocketState.Open) break;

                    await EnsureFreshSessionAsync();
                    await SendWsJsonAsync(new
                    {
                        topic = "phoenix",
                        @event = "heartbeat",
                        payload = new { },
                        @ref = NextRef()
                    }, ct);
                }
            }
            catch
            {
            }
        }

        private async Task ReceiveLoopAsync(ClientWebSocket ws, CancellationToken ct)
        {
            var buffer = new byte[16 * 1024];
            try
            {
                while (!ct.IsCancellationRequested && ws.State == WebSocketState.Open)
                {
                    using var ms = new MemoryStream();
                    WebSocketReceiveResult result;
                    do
                    {
                        result = await ws.ReceiveAsync(new ArraySegment<byte>(buffer), ct);
                        if (result.MessageType == WebSocketMessageType.Close)
                        {
                            return;
                        }
                        ms.Write(buffer, 0, result.Count);
                    } while (!result.EndOfMessage);

                    if (result.MessageType == WebSocketMessageType.Text)
                    {
                        string raw = Encoding.UTF8.GetString(ms.ToArray());
                        HandleWsMessage(raw);
                    }
                }
            }
            catch (OperationCanceledException)
            {
            }
            catch (Exception ex)
            {
                Log($"WebSocket Nube interrumpido: {ex.Message}");
            }
            finally
            {
                if (!ct.IsCancellationRequested)
                {
                    Disconnect();
                }
            }
        }

        private void HandleWsMessage(string raw)
        {
            try
            {
                using var doc = JsonDocument.Parse(raw);
                var root = doc.RootElement;
                string evt = root.TryGetProperty("event", out var eProp) ? eProp.GetString() ?? "" : "";
                string topic = root.TryGetProperty("topic", out var tProp) ? tProp.GetString() ?? "" : "";

                if (evt == "phx_reply" && topic == _channelTopic &&
                    root.TryGetProperty("payload", out var pProp) &&
                    pProp.TryGetProperty("status", out var sProp) &&
                    sProp.GetString() == "ok" && !_isJoined)
                {
                    _isJoined = true;
                    SetState(ConnectionState.Connected, "Supabase");
                    Log("Conectado en Nube (Supabase Realtime).");
                    return;
                }

                if (evt == "broadcast" && root.TryGetProperty("payload", out var bWrapper))
                {
                    string bEvent = bWrapper.TryGetProperty("event", out var be) ? be.GetString() ?? "" : "";
                    if (bEvent == "clip" && bWrapper.TryGetProperty("payload", out var bRecord))
                    {
                        ProcessClipElement(bRecord);
                    }
                    return;
                }

                if (evt == "postgres_changes" && root.TryGetProperty("payload", out var pgWrapper))
                {
                    if (pgWrapper.TryGetProperty("data", out var dataProp) &&
                        dataProp.TryGetProperty("record", out var recProp))
                    {
                        ProcessClipElement(recProp);
                    }
                    else if (pgWrapper.TryGetProperty("record", out var directRec))
                    {
                        ProcessClipElement(directRec);
                    }
                }
            }
            catch
            {
            }
        }

        private void ProcessClipElement(JsonElement el)
        {
            string source = el.TryGetProperty("source_device", out var s) ? s.GetString() ?? "" : "";
            string content = el.TryGetProperty("content", out var c) ? c.GetString() ?? "" : "";
            string? updatedAt = el.TryGetProperty("updated_at", out var u) ? u.GetString() : null;

            if (string.IsNullOrEmpty(content) || source == "windows")
                return;

            if (!string.IsNullOrEmpty(updatedAt) && DateTimeOffset.TryParse(updatedAt, out var dto))
            {
                long epochMs = dto.ToUnixTimeMilliseconds();
                if (epochMs < _lastProcessedEpochMs) return;
                if (epochMs == _lastProcessedEpochMs && content == _lastReceivedText) return;
                _lastProcessedEpochMs = epochMs;
            }
            else if (content == _lastReceivedText)
            {
                return;
            }

            _lastReceivedText = content;
            Log($"[Nube <- {source}] ({content.Length} chars)");
            MessageReceived?.Invoke(content);
        }

        private async Task SendWsJsonAsync(object payload, CancellationToken ct)
        {
            var ws = _ws;
            if (ws == null || ws.State != WebSocketState.Open) return;

            byte[] bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(payload));
            await _wsSendLock.WaitAsync(ct);
            try
            {
                if (ws.State == WebSocketState.Open)
                {
                    await ws.SendAsync(new ArraySegment<byte>(bytes), WebSocketMessageType.Text, true, ct);
                }
            }
            finally
            {
                _wsSendLock.Release();
            }
        }

        private string NextRef() => Interlocked.Increment(ref _refCounter).ToString();

        private static CloudAuthSession ParseAuthResponse(string json)
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            string access = root.GetProperty("access_token").GetString() ?? "";
            string refresh = root.TryGetProperty("refresh_token", out var rt) ? rt.GetString() ?? "" : "";
            long expiresAt = root.TryGetProperty("expires_at", out var ea) ? ea.GetInt64() : 0;
            if (expiresAt == 0 && root.TryGetProperty("expires_in", out var ei))
            {
                expiresAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds() + ei.GetInt64();
            }
            string userId = "";
            if (root.TryGetProperty("user", out var uProp) && uProp.TryGetProperty("id", out var idProp))
            {
                userId = idProp.GetString() ?? "";
            }
            return new CloudAuthSession
            {
                AccessToken = access,
                RefreshToken = refresh,
                UserId = userId,
                ExpiresAtUnix = expiresAt
            };
        }

        public void Disconnect()
        {
            _isJoined = false;
            var cts = Interlocked.Exchange(ref _wsCts, null);
            try { cts?.Cancel(); } catch { }
            try { cts?.Dispose(); } catch { }

            var ws = Interlocked.Exchange(ref _ws, null);
            try { ws?.Dispose(); } catch { }

            if (State != ConnectionState.Disconnected)
            {
                SetState(ConnectionState.Disconnected, null);
            }
        }

        private void SetState(ConnectionState state, string? detail)
        {
            State = state;
            StateChanged?.Invoke(state, detail);
        }

        private void Log(string message)
        {
            LogMessage?.Invoke($"[{DateTime.Now:HH:mm:ss}] {message}");
        }

        public void Dispose()
        {
            if (!_isDisposed)
            {
                Disconnect();
                _http.Dispose();
                _wsSendLock.Dispose();
                _isDisposed = true;
            }
            GC.SuppressFinalize(this);
        }
    }
}
