using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace TowerShareWindows
{
    public sealed class CloudAuthSession
    {
        public string IdToken { get; set; } = string.Empty;
        public string RefreshToken { get; set; } = string.Empty;
        public string LocalId { get; set; } = string.Empty;
        public long ExpiresAtUnix { get; set; }
    }

    /// <summary>
    /// Cliente Firebase Realtime Database ligero sin dependencias externas (Auth REST + SSE Stream + PUT REST).
    /// Compatible con redes que permiten dominios de Google / Firebase.
    /// </summary>
    public sealed class FirebaseCloudClient : IDisposable
    {
        private const string InternalEmailDomain = "ts.local";

        private readonly HttpClient _restHttp = new(new HttpClientHandler { AllowAutoRedirect = true })
        {
            Timeout = TimeSpan.FromSeconds(12)
        };

        private readonly HttpClient _sseHttp = new(new HttpClientHandler { AllowAutoRedirect = true })
        {
            Timeout = Timeout.InfiniteTimeSpan
        };

        private readonly SemaphoreSlim _refreshLock = new(1, 1);

        private CancellationTokenSource? _sseCts;
        private bool _isDisposed;
        private long _lastProcessedEpochMs;
        private string _lastReceivedText = string.Empty;

        private string _currentContent = string.Empty;
        private string _currentSourceDevice = string.Empty;
        private long? _currentUpdatedAtMs;

        public string FirebaseDbUrl { get; private set; } = string.Empty;
        public string FirebaseApiKey { get; private set; } = string.Empty;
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

        public static string NormalizeDbUrl(string rawUrl)
        {
            string clean = rawUrl.Trim();
            if (string.IsNullOrEmpty(clean)) return string.Empty;
            if (!clean.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
                !clean.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            {
                clean = "https://" + clean;
            }
            if (Uri.TryCreate(clean, UriKind.Absolute, out var uri) && !string.IsNullOrEmpty(uri.Host))
            {
                string portPart = uri.IsDefaultPort ? string.Empty : $":{uri.Port}";
                return $"{uri.Scheme.ToLowerInvariant()}://{uri.Host}{portPart}";
            }
            if (clean.EndsWith("/.json", StringComparison.OrdinalIgnoreCase))
            {
                clean = clean.Substring(0, clean.Length - "/.json".Length);
            }
            return clean.TrimEnd('/');
        }

        public void Configure(string dbUrl, string apiKey, CloudAuthSession? existingSession)
        {
            FirebaseDbUrl = NormalizeDbUrl(dbUrl);
            FirebaseApiKey = apiKey.Trim();
            Session = existingSession;
        }

        public async Task<CloudAuthSession> LoginAsync(string dbUrl, string apiKey, string username, string password)
        {
            FirebaseDbUrl = NormalizeDbUrl(dbUrl);
            FirebaseApiKey = apiKey.Trim();

            string email = NormalizeEmail(username);
            string body = JsonSerializer.Serialize(new
            {
                email,
                password,
                returnSecureToken = true
            });

            string url = $"https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key={Uri.EscapeDataString(FirebaseApiKey)}";
            using var req = new HttpRequestMessage(HttpMethod.Post, url)
            {
                Content = new StringContent(body, Encoding.UTF8, "application/json")
            };

            using var resp = await _restHttp.SendAsync(req);
            string raw = await resp.Content.ReadAsStringAsync();
            if (!resp.IsSuccessStatusCode)
            {
                throw new InvalidOperationException($"Error de acceso Firebase ({(int)resp.StatusCode}).");
            }

            using var doc = JsonDocument.Parse(raw);
            var root = doc.RootElement;
            string idToken = root.GetProperty("idToken").GetString() ?? "";
            string refresh = root.TryGetProperty("refreshToken", out var rt) ? rt.GetString() ?? "" : "";
            string localId = root.GetProperty("localId").GetString() ?? "";
            long expiresIn = 3600;
            if (root.TryGetProperty("expiresIn", out var ei) && long.TryParse(ei.GetString(), out long parsedExp))
            {
                expiresIn = parsedExp;
            }

            var session = new CloudAuthSession
            {
                IdToken = idToken,
                RefreshToken = refresh,
                LocalId = localId,
                ExpiresAtUnix = DateTimeOffset.UtcNow.ToUnixTimeSeconds() + expiresIn
            };

            Session = session;
            SessionUpdated?.Invoke(session);
            return session;
        }

        public async Task<CloudAuthSession?> EnsureFreshSessionAsync(bool forceRefresh = false)
        {
            var current = Session;
            if (current == null || string.IsNullOrEmpty(current.IdToken) || string.IsNullOrEmpty(FirebaseApiKey))
                return null;

            long nowUnix = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            if (!forceRefresh && current.ExpiresAtUnix > 0 && current.ExpiresAtUnix - nowUnix > 300)
                return current;

            if (string.IsNullOrEmpty(current.RefreshToken))
                return current;

            await _refreshLock.WaitAsync();
            try
            {
                current = Session;
                if (current == null) return null;
                nowUnix = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
                if (!forceRefresh && current.ExpiresAtUnix > 0 && current.ExpiresAtUnix - nowUnix > 300)
                    return current;

                string url = $"https://securetoken.googleapis.com/v1/token?key={Uri.EscapeDataString(FirebaseApiKey)}";
                using var form = new FormUrlEncodedContent(new[]
                {
                    new KeyValuePair<string, string>("grant_type", "refresh_token"),
                    new KeyValuePair<string, string>("refresh_token", current.RefreshToken)
                });

                using var resp = await _restHttp.PostAsync(url, form);
                if (!resp.IsSuccessStatusCode) return current;

                string raw = await resp.Content.ReadAsStringAsync();
                using var doc = JsonDocument.Parse(raw);
                var root = doc.RootElement;

                string newId = root.GetProperty("id_token").GetString() ?? current.IdToken;
                string newRefresh = root.TryGetProperty("refresh_token", out var rt) ? rt.GetString() ?? current.RefreshToken : current.RefreshToken;
                string newUid = root.TryGetProperty("user_id", out var uid) ? uid.GetString() ?? current.LocalId : current.LocalId;
                long expiresIn = 3600;
                if (root.TryGetProperty("expires_in", out var ei) && long.TryParse(ei.GetString(), out long parsedExp))
                {
                    expiresIn = parsedExp;
                }

                var updated = new CloudAuthSession
                {
                    IdToken = newId,
                    RefreshToken = newRefresh,
                    LocalId = newUid,
                    ExpiresAtUnix = DateTimeOffset.UtcNow.ToUnixTimeSeconds() + expiresIn
                };
                Session = updated;
                SessionUpdated?.Invoke(updated);
                return updated;
            }
            catch
            {
                return current;
            }
            finally
            {
                _refreshLock.Release();
            }
        }

        public Task ConnectAsync()
        {
            Disconnect();

            var current = Session;
            if (current == null || string.IsNullOrEmpty(current.IdToken) || string.IsNullOrEmpty(current.LocalId) || string.IsNullOrEmpty(FirebaseDbUrl))
            {
                throw new InvalidOperationException("Inicia sesión en Modo Nube primero.");
            }

            SetState(ConnectionState.Connecting, "Firebase");
            var cts = new CancellationTokenSource();
            _sseCts = cts;
            _ = Task.Run(() => ReceiveSseLoopAsync(cts.Token), cts.Token);
            return Task.CompletedTask;
        }

        private async Task ReceiveSseLoopAsync(CancellationToken ct)
        {
            try
            {
                var session = await EnsureFreshSessionAsync();
                if (session == null) return;

                string streamUrl = $"{FirebaseDbUrl}/clips/{Uri.EscapeDataString(session.LocalId)}.json?auth={Uri.EscapeDataString(session.IdToken)}";
                using var req = new HttpRequestMessage(HttpMethod.Get, streamUrl);
                req.Headers.Add("Accept", "text/event-stream");
                req.Headers.Add("Cache-Control", "no-cache");

                using var resp = await _sseHttp.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
                if (resp.StatusCode == HttpStatusCode.Unauthorized || resp.StatusCode == HttpStatusCode.Forbidden)
                {
                    await EnsureFreshSessionAsync(forceRefresh: true);
                    throw new HttpRequestException($"Auth Firebase expirada ({(int)resp.StatusCode})");
                }
                resp.EnsureSuccessStatusCode();

                using var stream = await resp.Content.ReadAsStreamAsync(ct);
                using var reader = new StreamReader(stream, Encoding.UTF8);

                SetState(ConnectionState.Connected, "Firebase");
                Log("Conectado en Nube (Firebase Realtime SSE).");

                bool isInitialPut = true;
                string eventName = "message";
                var dataBuilder = new StringBuilder();

                while (!ct.IsCancellationRequested)
                {
                    string? line = await reader.ReadLineAsync(ct).AsTask().WaitAsync(TimeSpan.FromSeconds(55), ct);
                    if (line == null) break;

                    if (line.Length == 0)
                    {
                        if (dataBuilder.Length > 0 || eventName == "keep-alive")
                        {
                            string dataStr = dataBuilder.ToString().Trim();
                            dataBuilder.Clear();

                            if (eventName == "put")
                            {
                                HandlePutEvent(dataStr, isInitialPut);
                                isInitialPut = false;
                            }
                            else if (eventName == "patch")
                            {
                                HandlePatchEvent(dataStr);
                            }
                            else if (eventName == "auth_revoked")
                            {
                                Log("Token Firebase expirado, renovando...");
                                await EnsureFreshSessionAsync(forceRefresh: true);
                                break;
                            }
                            else if (eventName == "cancel")
                            {
                                Log("Stream Firebase cancelado por el servidor.");
                                break;
                            }

                            eventName = "message";
                        }
                        continue;
                    }

                    if (line.StartsWith("event:", StringComparison.Ordinal))
                    {
                        eventName = line.Substring(6).Trim();
                    }
                    else if (line.StartsWith("data:", StringComparison.Ordinal))
                    {
                        if (dataBuilder.Length > 0) dataBuilder.Append('\n');
                        dataBuilder.Append(line.Substring(5).TrimStart());
                    }
                }
            }
            catch (OperationCanceledException)
            {
            }
            catch (Exception ex)
            {
                Log($"Conexión Firebase interrumpida: {ex.Message}");
            }
            finally
            {
                if (!ct.IsCancellationRequested)
                {
                    Disconnect();
                }
            }
        }

        private void HandlePutEvent(string rawJson, bool isInitialPut)
        {
            if (string.IsNullOrEmpty(rawJson) || rawJson == "null") return;
            try
            {
                using var doc = JsonDocument.Parse(rawJson);
                var root = doc.RootElement;
                string path = root.TryGetProperty("path", out var pProp) ? pProp.GetString() ?? "/" : "/";
                if (!root.TryGetProperty("data", out var dataEl) || dataEl.ValueKind == JsonValueKind.Null)
                    return;

                if (path == "/" && dataEl.ValueKind == JsonValueKind.Object)
                {
                    _currentContent = dataEl.TryGetProperty("content", out var c) ? c.GetString() ?? "" : "";
                    _currentSourceDevice = dataEl.TryGetProperty("source_device", out var s) ? s.GetString() ?? "" : "";
                    _currentUpdatedAtMs = ParseEpochMs(dataEl.TryGetProperty("updated_at", out var u) ? u : null);
                    ProcessClipValues(_currentContent, _currentSourceDevice, _currentUpdatedAtMs, isInitialPut);
                }
                else
                {
                    UpdateSingleKey(path.TrimStart('/'), dataEl);
                    ProcessClipValues(_currentContent, _currentSourceDevice, _currentUpdatedAtMs, false);
                }
            }
            catch
            {
            }
        }

        private void HandlePatchEvent(string rawJson)
        {
            if (string.IsNullOrEmpty(rawJson) || rawJson == "null") return;
            try
            {
                using var doc = JsonDocument.Parse(rawJson);
                var root = doc.RootElement;
                if (!root.TryGetProperty("data", out var dataEl) || dataEl.ValueKind != JsonValueKind.Object)
                    return;

                if (dataEl.TryGetProperty("content", out var c)) _currentContent = c.GetString() ?? "";
                if (dataEl.TryGetProperty("source_device", out var s)) _currentSourceDevice = s.GetString() ?? "";
                if (dataEl.TryGetProperty("updated_at", out var u)) _currentUpdatedAtMs = ParseEpochMs(u);
                ProcessClipValues(_currentContent, _currentSourceDevice, _currentUpdatedAtMs, false);
            }
            catch
            {
            }
        }

        private void UpdateSingleKey(string key, JsonElement el)
        {
            switch (key)
            {
                case "content":
                    _currentContent = el.GetString() ?? "";
                    break;
                case "source_device":
                    _currentSourceDevice = el.GetString() ?? "";
                    break;
                case "updated_at":
                    _currentUpdatedAtMs = ParseEpochMs(el);
                    break;
            }
        }

        private static long? ParseEpochMs(JsonElement? el)
        {
            if (!el.HasValue) return null;
            var v = el.Value;
            if (v.ValueKind == JsonValueKind.Number && v.TryGetInt64(out long num))
                return num;
            if (v.ValueKind == JsonValueKind.String)
            {
                string raw = v.GetString() ?? "";
                if (long.TryParse(raw, out long parsedNum)) return parsedNum;
                if (DateTimeOffset.TryParse(raw, out var dto)) return dto.ToUnixTimeMilliseconds();
            }
            return null;
        }

        private void ProcessClipValues(string content, string source, long? epochMs, bool isColdOrReconnect)
        {
            if (string.IsNullOrEmpty(content) || source == "windows")
                return;

            long nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            if (isColdOrReconnect)
            {
                if (!epochMs.HasValue) return;
                bool freshCold = _lastProcessedEpochMs == 0 && (nowMs - epochMs.Value) <= 30_000;
                bool newerReconnect = _lastProcessedEpochMs > 0 && epochMs.Value > _lastProcessedEpochMs;
                if (!freshCold && !newerReconnect)
                {
                    if (epochMs.Value > _lastProcessedEpochMs) _lastProcessedEpochMs = epochMs.Value;
                    return;
                }
                _lastProcessedEpochMs = epochMs.Value;
            }
            else if (epochMs.HasValue)
            {
                if (epochMs.Value < _lastProcessedEpochMs) return;
                if (epochMs.Value == _lastProcessedEpochMs && content == _lastReceivedText) return;
                _lastProcessedEpochMs = epochMs.Value;
            }
            else if (content == _lastReceivedText)
            {
                return;
            }

            _lastReceivedText = content;
            Log($"[Firebase <- {source}] ({content.Length} chars)");
            MessageReceived?.Invoke(content);
        }

        public async Task<bool> SendClipboardAsync(string text)
        {
            if (string.IsNullOrWhiteSpace(text) || string.IsNullOrEmpty(FirebaseDbUrl))
                return false;

            var session = await EnsureFreshSessionAsync();
            if (session == null || string.IsNullOrEmpty(session.IdToken) || string.IsNullOrEmpty(session.LocalId))
                return false;

            string body = JsonSerializer.Serialize(new
            {
                content = text,
                source_device = "windows",
                updated_at = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()
            });

            async Task<HttpStatusCode> ExecutePutAsync(CloudAuthSession s)
            {
                string url = $"{FirebaseDbUrl}/clips/{Uri.EscapeDataString(s.LocalId)}.json?auth={Uri.EscapeDataString(s.IdToken)}&print=silent";
                using var req = new HttpRequestMessage(HttpMethod.Put, url)
                {
                    Content = new StringContent(body, Encoding.UTF8, "application/json")
                };
                using var resp = await _restHttp.SendAsync(req);
                return resp.StatusCode;
            }

            try
            {
                var status = await ExecutePutAsync(session);
                if (status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden)
                {
                    session = await EnsureFreshSessionAsync(forceRefresh: true);
                    if (session == null) return false;
                    status = await ExecutePutAsync(session);
                }

                bool ok = (int)status >= 200 && (int)status < 300;
                if (ok) Log($"[Firebase -> Celular] ({text.Length} chars)");
                return ok;
            }
            catch
            {
                return false;
            }
        }

        public void Disconnect()
        {
            var cts = Interlocked.Exchange(ref _sseCts, null);
            try { cts?.Cancel(); } catch { }
            try { cts?.Dispose(); } catch { }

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
                _restHttp.Dispose();
                _sseHttp.Dispose();
                _refreshLock.Dispose();
                _isDisposed = true;
            }
            GC.SuppressFinalize(this);
        }
    }
}
