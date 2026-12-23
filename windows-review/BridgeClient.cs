using System.Text.Json;

namespace Bridge.Protocol;

/// <summary>
/// The receiver side: downloads the manifest, each file (streaming,
/// xxHash64 checked as it lands), and acks each file. Mirrors the
/// Android app's TransferClient (Transfer.kt).
/// </summary>
public class BridgeClient
{
    public class DownloadException : Exception
    {
        public DownloadException(string message) : base(message) { }
    }

    private static readonly JsonSerializerOptions Lenient = new() { PropertyNameCaseInsensitive = true };

    private static HttpClient NewClient(int connectTimeoutMs, int readTimeoutMs)
    {
        // LAN-only traffic must never go through a proxy: the sender
        // is a phone on the local network, a proxy would route it
        // out to the internet and the transfer would fail.
        var handler = new HttpClientHandler { UseProxy = false };
        return new HttpClient(handler) { Timeout = TimeSpan.FromMilliseconds(readTimeoutMs) };
    }

    // 1.0.10: v2 request: HMAC auth header, no token in URL.
    // Legacy descriptors (no key) keep the token query.
    private static HttpRequestMessage Request(TransferDescriptor d, string path)
    {
        var key = BridgeCrypto.KeyBytes(d.Key);
        var url = key != null
            ? $"http://{d.Host}:{d.Port}{path}"
            : $"http://{d.Host}:{d.Port}{path}{(path.Contains('?') ? "&" : "?")}token={d.Token}";
        var req = new HttpRequestMessage(HttpMethod.Get, url);
        if (key != null)
            req.Headers.Add(BridgeCrypto.AuthHeader,
                BridgeCrypto.MakeAuthHeader(key, path, d.Session));
        return req;
    }

    public static async Task<PackageManifest> DownloadManifestAsync(
        TransferDescriptor descriptor, int connectTimeoutMs = 5000, CancellationToken ct = default)
    {
        if (NetworkUtil.NowMs() > descriptor.ExpiresAt)
            throw new DownloadException("This transfer session has expired");
                try
        {
            using var client = NewClient(connectTimeoutMs, 120_000);
            // 1.0.16: learn sender clock offset via probe first.
            var probeKey = BridgeCrypto.KeyBytes(descriptor.Key);
            if (probeKey != null)
            {
                try
                {
                    var nonce = Guid.NewGuid().ToString("N")[..22];
                    using var presp = await client.GetAsync(
                        $"http://{descriptor.Host}:{descriptor.Port}/probe?nonce={nonce}", ct);
                    var body = (await presp.Content.ReadAsStringAsync(ct)).Trim();
                    var serverTs = long.Parse(body[(body.LastIndexOf(':') + 1)..]);
                    if (body == BridgeCrypto.HmacHex(
                            BridgeCrypto.Subkey(probeKey, "probe"), $"probe:{nonce}:{serverTs}")
                        + ":" + serverTs)
                        if (BridgeCrypto.ClockOffsets.Count >= 32) BridgeCrypto.ClockOffsets.Clear();
                        BridgeCrypto.ClockOffsets[descriptor.Session] =
                            serverTs - DateTimeOffset.UtcNow.ToUnixTimeSeconds();
                }
                catch { }
            }
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(connectTimeoutMs);
            using var resp = await client.SendAsync(Request(descriptor, "/manifest"), HttpCompletionOption.ResponseHeadersRead, cts.Token);
            if (!resp.IsSuccessStatusCode)
                throw new DownloadException($"Transfer failed (HTTP {(int)resp.StatusCode})");
            // 1.0.21: manifest cap 16 MiB like Android.
            if (resp.Content.Headers.ContentLength > 16 * 1024 * 1024)
                throw new DownloadException("Manifest too large");
            // 1.0.22: stream with hard cap, chunked included.
            byte[] raw;
            await using (var ms = new MemoryStream())
            {
                await using var stream = await resp.Content.ReadAsStreamAsync(ct);
                var mbuf = new byte[64 * 1024];
                int mn;
                while ((mn = await stream.ReadAsync(mbuf, 0, mbuf.Length, ct)) > 0)
                {
                    if (ms.Length + mn > 16 * 1024 * 1024)
                        throw new DownloadException("Manifest too large");
                    ms.Write(mbuf, 0, mn);
                }
                raw = ms.ToArray();
            }
            var key = BridgeCrypto.KeyBytes(descriptor.Key);
            var json = key != null
                ? System.Text.Encoding.UTF8.GetString(BridgeCrypto.Decrypt(key, raw, $"s2r:manifest:{descriptor.Session}"))
                : System.Text.Encoding.UTF8.GetString(raw);
            return JsonSerializer.Deserialize<PackageManifest>(json, Lenient)
                ?? throw new DownloadException("Bad manifest from sender");
        }
        catch (TaskCanceledException)
        {
            throw new DownloadException(
                $"Could not reach the sender at {descriptor.Host}. " +
                "You are not on the same network as the sender, ask the sender to show a new QR.");
        }
        catch (HttpRequestException)
        {
            throw new DownloadException(
                $"Could not connect to the sender at {descriptor.Host}. " +
                "You are not on the same network as the sender, ask the sender to show a new QR.");
        }
    }

    /// <summary>Best-effort: tell the sender a file arrived and passed
    /// its hash check. A lost ack is harmless, the receiver re-acks
    /// everything it has when it reconnects to resume.</summary>
    public static async Task AckAsync(TransferDescriptor descriptor, int index)
    {
        try
        {
                        using var client = NewClient(5000, 10_000);
            using var resp = await client.SendAsync(Request(descriptor, $"/ack?i={index}"));
            _ = resp.StatusCode;
        }
        catch { }
    }

    /// <summary>2.2.60: tell the sender the receiver is fully done —
    /// every file verified AND finalised. Until the sender hears
    /// this it keeps the connection open, so it cannot kill a
    /// receiver still finalising the last file at 100%.
    /// 2.3.6 port (Android): returns true only on HTTP 200, so
    /// the caller can retry. A single lost /done used to leave
    /// the sender warning forever. Never throws.</summary>
    public static async Task<bool> DoneAsync(TransferDescriptor descriptor)
    {
        try
        {
                        using var client = NewClient(5000, 10_000);
            using var resp = await client.SendAsync(Request(descriptor, "/done"));
            return resp.IsSuccessStatusCode;
        }
        catch { return false; }
    }

    /// <summary>1.0.5: keep-alive (Quick Share). The receiver pings
    /// every 10s while a transfer is running, so both sides know
    /// the other is still there. Returns true only on HTTP 200.
    /// Never throws; a failure is just a missed ping. Mirrors the
    /// Android app's TransferClient.ping. The Android sender had
    /// /ping since 2.2.0; the Windows server only gained it in
    /// 1.0.5, so a Windows receiver pinging an old Android sender
    /// gets a 404 and treats it as a missed ping, which is safe.</summary>
    public static async Task<bool> PingAsync(TransferDescriptor descriptor)
    {
        try
        {
                        using var client = NewClient(5000, 10_000);
            using var resp = await client.SendAsync(Request(descriptor, "/ping"));
            return resp.IsSuccessStatusCode;
        }
        catch { return false; }
    }

    /// <summary>Download one file, streaming it to dest and returning
    /// its xxHash64. Each read gets 30s (a stall timeout, like the
    /// Android app's socket read timeout), not a total timeout: a
    /// 3 GB file legitimately takes minutes, a dead connection must
    /// surface in ~30s. HttpClient.Timeout is a TOTAL timeout, so it
    /// is infinite here and each ReadAsync is bounded instead.</summary>
    public static async Task<string> DownloadFileAsync(
        TransferDescriptor descriptor, int index, string dest,
        Action<long, long>? onProgress = null, CancellationToken ct = default,
        long expectedSize = 0)
    {
                try
        {
            using var client = new HttpClient(new HttpClientHandler { UseProxy = false })
                { Timeout = Timeout.InfiniteTimeSpan };
            // 1.0.20: within-file resume from existing .part.
            long resumeOffset = 0;
            try {
                var fi = new FileInfo(dest);
                if (expectedSize > 0 && fi.Exists && fi.Length > 0 && fi.Length < expectedSize)
                    resumeOffset = fi.Length;
            } catch { }
            using var resp = await client.SendAsync(Request(descriptor, $"/file?i={index}&off={resumeOffset}"), HttpCompletionOption.ResponseHeadersRead, ct);
            if (!resp.IsSuccessStatusCode)
                throw new DownloadException($"Transfer failed (HTTP {(int)resp.StatusCode})");
            var encrypted = resp.Headers.Contains("X-Bridge-Encrypted");
            var key = BridgeCrypto.KeyBytes(descriptor.Key);
            if (key != null && !encrypted)
                throw new DownloadException("Sender did not encrypt; refusing plaintext");
            if (encrypted && key == null)
                throw new DownloadException("Encrypted stream without a session key");
            var total = resp.Content.Headers.ContentLength ?? 0;
            var downloaded = resumeOffset;
            var hasher = new System.IO.Hashing.XxHash64();
            var buf = new byte[256 * 1024];
            long frameCounter = 0;
            await using var input = await resp.Content.ReadAsStreamAsync(ct);
            if (resumeOffset > 0)
            {
                await using var existing = File.OpenRead(dest);
                var pbuf = new byte[256 * 1024];
                int pn;
                while ((pn = await existing.ReadAsync(pbuf, 0, pbuf.Length, ct)) > 0)
                    hasher.Append(pbuf.AsSpan(0, pn));
            }
            await using var output = resumeOffset > 0
                ? new FileStream(dest, FileMode.Append, FileAccess.Write)
                : File.Create(dest);
            while (true)
            {
                byte[] chunk;
                int n;
                if (encrypted)
                {
                    var frame = await Task.Run(() => BridgeCrypto.ReadFrame(input, key!, $"s2r:f:{descriptor.Session}:{index}:{resumeOffset}:{frameCounter++}"), ct)
                        .WaitAsync(TimeSpan.FromSeconds(30), ct);
                    if (frame == null) break;
                    chunk = frame;
                    n = frame.Length;
                }
                else
                {
                    n = await input.ReadAsync(buf, 0, buf.Length, ct)
                        .WaitAsync(TimeSpan.FromSeconds(30), ct);
                    if (n == 0) break;
                    chunk = buf;
                }
                if (expectedSize > 0 && downloaded + n > expectedSize)
                    throw new DownloadException("Sender sent more than manifest size");
                hasher.Append(chunk.AsSpan(0, n));
                await output.WriteAsync(chunk, 0, n, ct);
                downloaded += n;
                onProgress?.Invoke(downloaded, total);
            }
            onProgress?.Invoke(downloaded, total);
            return hasher.GetCurrentHashAsUInt64().ToString("x16");
        }
        catch (TimeoutException)
        {
            throw new DownloadException(
                $"Could not reach the sender at {descriptor.Host}. " +
                "You are not on the same network as the sender, ask the sender to show a new QR.");
        }
        catch (TaskCanceledException)
        {
            throw new DownloadException(
                $"Could not reach the sender at {descriptor.Host}. " +
                "You are not on the same network as the sender, ask the sender to show a new QR.");
        }
        catch (HttpRequestException)
        {
            throw new DownloadException(
                $"Could not connect to the sender at {descriptor.Host}. " +
                "You are not on the same network as the sender, ask the sender to show a new QR.");
        }
    }
}
