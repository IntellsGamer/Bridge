using System.Text.Json;
using Bridge.Protocol;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;
using QRCoder;

namespace Bridge.Windows;

/// <summary>
/// Bridge for Windows: one window, a WebView2 showing the Material You
/// page, and the C# side doing the real work (file picking, the
/// transfer server/client, QR codes). The page talks to C# through
/// WebView2 WebMessages; C# talks back through window.bridgeEvent().
/// Two-way: this PC can send to Android and receive from Android,
/// speaking the exact same protocol as the Android app (Transfer.kt).
/// </summary>
public class MainForm : Form
{
    public const string AppVersion = "1.0.20";
    private readonly WebView2 _web = new() { Dock = DockStyle.Fill };
    private UiServer? _uiServer;

    private readonly List<SendFile> _selection = new();
    private BridgeServer? _server;
    private string? _sendPayload;
    private string? _sendQrDataUrl;
    private string _sendHost = "";
    // Progress arrives per 8 KB chunk; a 3 GB file would flood the
    // UI thread with ~400k script calls. Throttle to 4 per second.
    private DateTime _lastProgressSent = DateTime.MinValue;
    // 1.0.4: live speed and ETA under the overall bar, once a second.
    private readonly SpeedMeter _sendSpeed = new();
    private readonly SpeedMeter _receiveSpeed = new();
    private long _lastSendSpeedMs;
    private long _lastReceiveSpeedMs;
    private string _sendSpeedText = "";
    private string _receiveSpeedText = "";
    // 1.0.4: the folder the current receive is landing in, so a tap
    // on a received file can open it.
    private string _receiveDestDir = "";

    private TransferDescriptor? _receiveDesc;
    private PackageManifest? _receiveManifest;
    private readonly HashSet<int> _receivedIndices = new();
    private readonly List<(string Path, long Size)> _receivedFiles = new();
    private long _receivedBytes;
    // 2.3.8: sliding-window receive (Android 2.2.64). Up to 3 small
    // files download in parallel; when one finishes the next starts
    // at once. The in-flight map holds each running file's bytes
    // so far, so overall progress is received + in-flight. Guarded
    // by _receiveLock because several download tasks update it.
    private readonly object _receiveLock = new();
    private readonly Dictionary<int, long> _inFlight = new();
    private CancellationTokenSource? _receiveCts;
    private bool _resumeWithNewQr;
    private string? _resumeSession;
    // 1.0.7 port (Android 2.3.35): one direction at a time. While a
    // receive runs, starting a send is refused, and the other way
    // round. _receiveFinished stops the keep-alive loop from
    // reporting a disconnect over the Done screen.
    private volatile bool _receiving;
    private volatile bool _receiveFinished;
    // 1.0.7: a file that hits 100% signals here so its downloading
    // slot frees at once and the next download starts while the
    // finished file is still checksumming (hash compare, move, ack).
    private System.Threading.Channels.Channel<int>? _downloadedChannel;

    private static readonly JsonSerializerOptions JsonOpts = new() { PropertyNamingPolicy = null };

    public MainForm()
    {
        Text = "Bridge";
        Width = 900;
        Height = 650;
        StartPosition = FormStartPosition.CenterScreen;
        Controls.Add(_web);
        Load += async (_, _) => await InitWebViewAsync();
        FormClosing += (_, _) =>
        {
            _receiveCts?.Cancel();
            _server?.Stop();
            _uiServer?.Dispose();
        };
    }

    // 1.0.8: settings (theme, receive folder) persist in AppStore.
    private AppStore.Settings _settings = AppStore.LoadSettings();
    // 1.0.8: transfer timing for stats, and card-event throttles.
    private long _sendStartMs;
    private long _receiveStartMs;
    private readonly Dictionary<int, long> _lastSendCardMs = new();
    private readonly Dictionary<int, long> _lastReceiveCardMs = new();
    private bool _sendRecorded;

    private string DownloadsDir =>
        !string.IsNullOrWhiteSpace(_settings.ReceiveDir)
            ? _settings.ReceiveDir!
            : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "Bridge");

    /// <summary>1.0.4: open a received file in its default app.
    /// The path is relative to the receive folder; anything that
    /// would escape it is refused.</summary>
    private void OpenReceivedFile(string relativePath)
    {
        try
        {
            if (string.IsNullOrWhiteSpace(_receiveDestDir) || string.IsNullOrWhiteSpace(relativePath)) return;
            if (!NetworkUtil.IsPathInside(_receiveDestDir, relativePath)) return;
            var full = Path.GetFullPath(Path.Combine(_receiveDestDir, relativePath.Replace('/', Path.DirectorySeparatorChar)));
            if (!File.Exists(full)) return;
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo
            {
                FileName = full, UseShellExecute = true,
            });
        }
        catch { }
    }

    /// <summary>1.0.8: choose where received files are saved
    /// (Android Settings > Receiving).</summary>
    private void PickReceiveDir()
    {
        using var dlg = new FolderBrowserDialog
        {
            Description = "Save received files to",
            UseDescriptionForTitle = true,
            ShowNewFolderButton = true,
            SelectedPath = DownloadsDir,
        };
        if (dlg.ShowDialog(this) != DialogResult.OK) return;
        _settings.ReceiveDir = dlg.SelectedPath;
        AppStore.SaveSettings(_settings);
        SendToJs(new { type = "receiveDir", downloadsDir = DownloadsDir, storageBytes = StorageUsedBytes() });
    }

    /// <summary>1.0.8: bytes under the receive folder, for the You
    /// page Storage card. Capped walk so a huge folder cannot hang
    /// the UI.</summary>
    private long StorageUsedBytes()
    {
        try
        {
            if (!Directory.Exists(DownloadsDir)) return 0;
            long total = 0;
            var count = 0;
            foreach (var f in Directory.EnumerateFiles(DownloadsDir, "*", SearchOption.AllDirectories))
            {
                try { total += new FileInfo(f).Length; } catch { }
                if (++count > 200_000) break;
            }
            return total;
        }
        catch { return 0; }
    }

    /// <summary>1.0.8: delete everything in the receive folder
    /// (Android You > Clean up, behind a confirm dialog in the
    /// page). Only ever inside DownloadsDir.</summary>
    private void CleanupReceived()
    {
        try
        {
            if (!Directory.Exists(DownloadsDir)) return;
            foreach (var f in Directory.EnumerateFiles(DownloadsDir, "*", SearchOption.AllDirectories))
            {
                try { File.Delete(f); } catch { }
            }
            foreach (var d in Directory.EnumerateDirectories(DownloadsDir, "*", SearchOption.AllDirectories)
                         .OrderByDescending(p => p.Length))
            {
                try { Directory.Delete(d, false); } catch { }
            }
        }
        catch { }
    }

    // ---------- WebView ----------

    private async Task InitWebViewAsync()
    {
        _uiServer = new UiServer();
        var userData = Path.Combine(AppContext.BaseDirectory, "webview2-data");
        var env = await CoreWebView2Environment.CreateAsync(null, userData);
        await _web.EnsureCoreWebView2Async(env);
        _web.CoreWebView2.PermissionRequested += (_, e) =>
        {
            if (e.PermissionKind == CoreWebView2PermissionKind.Camera)
                e.State = CoreWebView2PermissionState.Allow;
        };
        _web.CoreWebView2.WebMessageReceived += (_, e) => OnWebMessage(e.TryGetWebMessageAsString());
        _web.CoreWebView2.Navigate(_uiServer.Url);
    }

    private void SendToJs(object payload)
    {
        if (_web.CoreWebView2 == null) return;
        var json = JsonSerializer.Serialize(payload, JsonOpts);
        var script = "window.bridgeEvent(" + json + ")";
        if (InvokeRequired) BeginInvoke(() => { try { _ = _web.CoreWebView2.ExecuteScriptAsync(script); } catch { } });
        else { try { _ = _web.CoreWebView2.ExecuteScriptAsync(script); } catch { } }
    }

    private void OnWebMessage(string json)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            var type = root.GetProperty("type").GetString();
            switch (type)
            {
                case "ready":
                    SendToJs(new
                    {
                        type = "init",
                        lanIps = NetworkUtil.AllLanIpv4(),
                        downloadsDir = DownloadsDir,
                        version = AppVersion,
                        theme = _settings.Theme,
                        stats = AppStore.StatsForUi(),
                        crashLog = AppStore.ReadCrash(),
                        storageBytes = StorageUsedBytes(),
                    });
                    break;
                case "setTheme":
                    _settings.Theme = root.GetProperty("theme").GetString() ?? "system";
                    AppStore.SaveSettings(_settings);
                    break;
                case "pickReceiveDir":
                    PickReceiveDir();
                    break;
                case "clearStats":
                    AppStore.ClearStats();
                    SendToJs(new { type = "stats", stats = AppStore.StatsForUi(), storageBytes = StorageUsedBytes() });
                    break;
                case "getStats":
                    SendToJs(new { type = "stats", stats = AppStore.StatsForUi(), storageBytes = StorageUsedBytes() });
                    break;
                case "clearCrash":
                    AppStore.ClearCrash();
                    SendToJs(new { type = "crashLog", crashLog = (string?)null });
                    break;
                case "cleanupReceived":
                    CleanupReceived();
                    SendToJs(new { type = "stats", stats = AppStore.StatsForUi(), storageBytes = StorageUsedBytes() });
                    break;
                case "pickFiles": PickFiles(); break;
                case "pickFolder": PickFolder(); break;
                case "removeFile":
                    RemoveSelected(root.GetProperty("index").GetInt32());
                    break;
                case "clearSelection":
                    _selection.Clear();
                    SendSelection();
                    break;
                case "startSend": _ = StartSendAsync(); break;
                case "cancelSend": CancelSend(); break;
                case "useIp":
                    UseIp(root.GetProperty("ip").GetString() ?? "");
                    break;
                case "sendStatus":
                    SendStatus();
                    break;
                case "scanPayload":
                    _ = ReceiveFromPayloadAsync(root.GetProperty("payload").GetString() ?? "");
                    break;
                case "connectDirect":
                    if (_receiveDesc != null) _ = DownloadAndImportAsync(_receiveDesc, resume: false);
                    break;
                case "cancelReceive": CancelReceive(); break;
                case "pairAgain":
                    if (_receiveDesc != null) _ = DownloadAndImportAsync(_receiveDesc, resume: true);
                    break;
                case "scanNewQr":
                    _resumeWithNewQr = true;
                    _resumeSession = _receiveDesc?.Session;
                    _receiveDesc = null;
                    SendToJs(new { type = "receiveState", state = "scanning", message = "" });
                    break;
                case "openDownloads":
                    try
                    {
                        Directory.CreateDirectory(DownloadsDir);
                        System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo
                        {
                            FileName = DownloadsDir, UseShellExecute = true,
                        });
                    }
                    catch { }
                    break;
                case "openFile":
                    // 1.0.4: tap a received file to open it in the
                    // app that handles it. The page sends the path
                    // relative to the receive folder; resolve it
                    // against that folder and never outside it.
                    OpenReceivedFile(root.GetProperty("path").GetString() ?? "");
                    break;
            }
        }
        catch { }
    }

    // ---------- Send side ----------

    private void PickFiles()
    {
        using var dlg = new OpenFileDialog
        {
            Multiselect = true,
            Title = "Choose files to send",
            Filter = "All files (*.*)|*.*",
        };
        if (dlg.ShowDialog(this) != DialogResult.OK) return;
        foreach (var full in dlg.FileNames)
        {
            if (_selection.Any(f => f.FullPath.Equals(full, StringComparison.OrdinalIgnoreCase))) continue;
            var parent = Path.GetFileName(Path.GetDirectoryName(full)) ?? "";
            var rel = string.IsNullOrEmpty(parent)
                ? Path.GetFileName(full)
                : parent + "/" + Path.GetFileName(full);
            _selection.Add(new SendFile { RelativePath = rel, FullPath = full, Size = new FileInfo(full).Length, XxHash = "" });
        }
        SendSelection();
    }

    private void PickFolder()
    {
        using var dlg = new FolderBrowserDialog
        {
            Description = "Choose a folder to send",
            UseDescriptionForTitle = true,
            ShowNewFolderButton = false,
        };
        if (dlg.ShowDialog(this) != DialogResult.OK) return;
        var folder = dlg.SelectedPath;
        var folderName = Path.GetFileName(folder.TrimEnd(Path.DirectorySeparatorChar));
        foreach (var full in Directory.GetFiles(folder, "*", SearchOption.AllDirectories).OrderBy(p => p))
        {
            if (_selection.Any(f => f.FullPath.Equals(full, StringComparison.OrdinalIgnoreCase))) continue;
            var rel = folderName + "/" + Path.GetRelativePath(folder, full).Replace(Path.DirectorySeparatorChar, '/');
            _selection.Add(new SendFile { RelativePath = rel, FullPath = full, Size = new FileInfo(full).Length, XxHash = "" });
        }
        SendSelection();
    }

    private void RemoveSelected(int index)
    {
        if (index < 0 || index >= _selection.Count) return;
        _selection.RemoveAt(index);
        SendSelection();
    }

    private void SendSelection()
    {
        SendToJs(new
        {
            type = "selection",
            files = _selection.Select(f => new { path = f.RelativePath, size = f.Size }).ToList(),
            totalBytes = _selection.Sum(f => f.Size),
        });
    }

    private async Task StartSendAsync()
    {
        if (_selection.Count == 0 || _server != null) return;
        // 1.0.7: one direction at a time (Android 2.3.35).
        if (_receiving)
        {
            SendToJs(new { type = "error", message = "A receive is running. Finish or cancel it before sending." });
            return;
        }
        // 1.0.4: fresh speed meter for this transfer.
        _sendSpeed.Reset();
        _sendSpeedText = "";
        _lastSendSpeedMs = 0;
        // Hash each file first, like the Android sender's "Checking files…" step.
        for (var i = 0; i < _selection.Count; i++)
        {
            SendToJs(new { type = "hashing", done = i, total = _selection.Count });
            var f = _selection[i];
            f.XxHash = await Task.Run(() => NetworkUtil.XxHashFile(f.FullPath));
        }
        SendToJs(new { type = "hashing", done = _selection.Count, total = _selection.Count });

        var session = NetworkUtil.NewSessionId();
        var token = NetworkUtil.NewToken();
        var server = new BridgeServer(_selection, session, token,
            NetworkUtil.NowMs() + 10 * 60 * 1000,
            sessionKey: BridgeCrypto.KeyBytes(BridgeCrypto.NewKey()));
        _sendStartMs = 0;
        _sendRecorded = false;
        lock (_lastSendCardMs) { _lastSendCardMs.Clear(); }
        server.StateChanged += s =>
        {
            SendToJs(new
            {
                type = "sendState",
                state = s.ToString().ToLowerInvariant(),
                message = "",
                receiverDone = server.ReceiverDone,
            });
            if (s == ServerState.Downloading && _sendStartMs == 0)
                _sendStartMs = NetworkUtil.NowMs();
            // 1.0.8: record stats once, when every file is acked.
            if (s == ServerState.Completed && !_sendRecorded)
            {
                _sendRecorded = true;
                var duration = _sendStartMs > 0 ? NetworkUtil.NowMs() - _sendStartMs : 0;
                var name = _selection.Count == 1
                    ? _selection[0].RelativePath
                    : $"{_selection.Count} files";
                AppStore.RecordSent(server.TotalBytes, _selection.Count, duration, name,
                    _selection.Count == 1 ? _selection[0].FullPath : "");
                SendToJs(new { type = "stats", stats = AppStore.StatsForUi(), storageBytes = StorageUsedBytes() });
            }
            // Switch the page to the transfer view at once: the
            // first file chunk can be a moment away, and the QR
            // must not sit there while the phone is downloading.
            if (s == ServerState.Downloading)
                SendSendProgress(server);
        };
        server.ProgressChanged += (sent, total) =>
        {
            var now = DateTime.UtcNow;
            if (sent < total && (now - _lastProgressSent).TotalMilliseconds < 250) return;
            _lastProgressSent = now;
            SendSendProgress(server, sent, total);
        };
        // 1.0.8: per-file card progress, throttled like Android
        // 2.3.40 (50ms per file, 100% immediate).
        server.FileProgressChanged += (index, sent) =>
        {
            var total = _selection[index].Size;
            var nowMs = NetworkUtil.NowMs();
            lock (_lastSendCardMs)
            {
                var last = _lastSendCardMs.GetValueOrDefault(index);
                if (sent < total && nowMs - last < 50) return;
                _lastSendCardMs[index] = nowMs;
            }
            SendToJs(new { type = "sendCard", index, sent, total });
        };
        server.FileAcked += index =>
            SendToJs(new { type = "sendAcked", index });
        server.Start();
        _server = server;

        // The reachable address, not the first one enumerated: a PC
        // often has virtual adapters (VMware/Hyper-V) whose address
        // no phone can reach.
        var host = NetworkUtil.PreferredLanIp() ?? "0.0.0.0";
        _sendHost = host;
        // 1.0.3: the receiver files this transfer under
        // Downloads\Bridge\<this PC's name>.
        var desc = server.DescriptorFor(host, "same-wifi",
            senderName: NetworkUtil.SanitizeFolderName(Environment.MachineName));
        _sendPayload = desc.ToQrPayload();
        _sendQrDataUrl = "data:image/png;base64," + Convert.ToBase64String(RenderQrPng(_sendPayload));
        SendToJs(new
        {
            type = "sendStarted",
            qr = _sendQrDataUrl,
            payload = _sendPayload,
            host,
            lanIps = NetworkUtil.AllLanIpv4(),
            port = server.Port,
            fileCount = _selection.Count,
            totalBytes = _selection.Sum(f => f.Size),
            files = _selection.Select(f => new { path = f.RelativePath, size = f.Size }).ToList(),
        });
    }

    /// <summary>One progress event to the page, with the current
    /// file. Used by the throttled stream and by the Downloading
    /// state change, so the view switches at once.</summary>
    private void SendSendProgress(BridgeServer server, long sent = -1, long total = -1)
    {
        if (sent < 0) sent = server.SentBytes;
        if (total < 0) total = server.TotalBytes;
        // 1.0.4: live speed and ETA, once a second, under the bar.
        var nowMs = NetworkUtil.NowMs();
        _sendSpeed.Add(nowMs, sent);
        if (nowMs - _lastSendSpeedMs >= 1000 || sent >= total)
        {
            _lastSendSpeedMs = nowMs;
            _sendSpeedText = NetworkUtil.FormatSpeedLine(sent, total, _sendSpeed.BytesPerSecond());
        }
        SendToJs(new
        {
            type = "sendProgress",
            sentBytes = sent,
            totalBytes = total,
            currentIndex = server.CurrentIndex,
            currentSent = server.CurrentSent,
            currentName = server.CurrentIndex >= 0 && server.CurrentIndex < _selection.Count
                ? _selection[server.CurrentIndex].RelativePath : "",
            speed = _sendSpeedText,
        });
    }

    /// <summary>The page's 2s poll while the QR is showing, and the
    /// answer to a tap on another LAN address: the server keeps
    /// running on the same port, only the advertised host changes,
    /// so the QR is regenerated for the same session.</summary>
    private void SendStatus()
    {
        var server = _server;
        if (server == null) return;
        SendToJs(new
        {
            type = "sendStatus",
            state = server.State.ToString().ToLowerInvariant(),
            sentBytes = server.SentBytes,
            totalBytes = server.TotalBytes,
            currentIndex = server.CurrentIndex,
            currentSent = server.CurrentSent,
            currentName = server.CurrentIndex >= 0 && server.CurrentIndex < _selection.Count
                ? _selection[server.CurrentIndex].RelativePath : "",
        });
    }

    private void UseIp(string ip)
    {
        var server = _server;
        if (server == null || string.IsNullOrWhiteSpace(ip)) return;
        if (!NetworkUtil.AllLanIpv4().Contains(ip)) return;
        _sendHost = ip;
        var desc = server.DescriptorFor(ip, "same-wifi",
            senderName: NetworkUtil.SanitizeFolderName(Environment.MachineName));
        _sendPayload = desc.ToQrPayload();
        _sendQrDataUrl = "data:image/png;base64," + Convert.ToBase64String(RenderQrPng(_sendPayload));
        SendToJs(new
        {
            type = "sendStarted",
            qr = _sendQrDataUrl,
            payload = _sendPayload,
            host = ip,
            lanIps = NetworkUtil.AllLanIpv4(),
            port = server.Port,
            fileCount = _selection.Count,
            totalBytes = _selection.Sum(f => f.Size),
            files = _selection.Select(f => new { path = f.RelativePath, size = f.Size }).ToList(),
        });
    }

    private static byte[] RenderQrPng(string payload)
    {
        using var gen = new QRCodeGenerator();
        var data = gen.CreateQrCode(payload, QRCodeGenerator.ECCLevel.M);
        return new PngByteQRCode(data).GetGraphic(20);
    }

    private void CancelSend()
    {
        _server?.Stop();
        _server = null;
        _sendPayload = null;
        _sendQrDataUrl = null;
        SendToJs(new { type = "sendState", state = "cancelled", message = "" });
    }

    // ---------- Receive side ----------

    private async Task ReceiveFromPayloadAsync(string payload)
    {
        var desc = TransferDescriptor.FromQrPayload(payload);
        if (desc == null)
        {
            SendToJs(new { type = "receiveState", state = "failed", message = "That QR code is not a Bridge transfer. Try scanning the sender's QR again." });
            return;
        }
        // Scan-new-QR resume: a different session starts fresh.
        var resume = false;
        if (_resumeWithNewQr)
        {
            resume = desc.Session == _resumeSession;
            _resumeWithNewQr = false;
            _resumeSession = null;
            if (!resume)
            {
                _receivedIndices.Clear();
                _receivedFiles.Clear();
                _receivedBytes = 0;
            }
        }
        _receiveDesc = desc;
        if (desc.IsDirect && !string.IsNullOrEmpty(desc.Ssid))
        {
            // This PC cannot join the sender's hotspot by itself yet:
            // show the network name and password so the user joins it
            // in Windows Wi-Fi settings, then taps Connect.
            SendToJs(new
            {
                type = "needWifi",
                ssid = desc.Ssid,
                password = desc.HotspotPass ?? "",
                host = desc.Host,
            });
            return;
        }
        await DownloadAndImportAsync(desc, resume);
    }

    /// <summary>1.0.7: wrapper for one-direction-at-a-time and the
    /// keep-alive loop. The receive itself is the inner method.</summary>
    private async Task DownloadAndImportAsync(TransferDescriptor desc, bool resume)
    {
        if (_server != null)
        {
            SendToJs(new
            {
                type = "receiveState",
                state = "failed",
                message = "A send is running. Finish or cancel it before receiving.",
            });
            return;
        }
        _receiving = true;
        _receiveFinished = false;
        using var pingCts = new CancellationTokenSource();
        var pingLoop = KeepAliveLoopAsync(desc, pingCts.Token);
        try
        {
            await DownloadAndImportInnerAsync(desc, resume);
        }
        finally
        {
            pingCts.Cancel();
            _receiving = false;
            try { await pingLoop; } catch { }
        }
    }

    /// <summary>1.0.7 port (Android 2.2.0/2.3.26): ping the sender
    /// every 10s while receiving. Two missed pings in a row means
    /// the sender is gone: cancel the downloads and offer to pair
    /// again, instead of waiting for a file stream to stall out.
    /// Before this the PC only pinged before each file, so a sender
    /// dying during a long file or a long dedup hash went unnoticed.</summary>
    private async Task KeepAliveLoopAsync(TransferDescriptor desc, CancellationToken ct)
    {
        var failures = 0;
        try
        {
            while (!ct.IsCancellationRequested)
            {
                await Task.Delay(10_000, ct);
                if (_receiveFinished) return;
                if (await BridgeClient.PingAsync(desc))
                {
                    failures = 0;
                    continue;
                }
                failures++;
                if (failures >= 2 && !_receiveFinished)
                {
                    SendToJs(new
                    {
                        type = "receiveState",
                        state = "disconnected",
                        message = "Connection lost. The sender stopped answering.",
                    });
                    _receiveCts?.Cancel();
                    return;
                }
            }
        }
        catch (OperationCanceledException) { }
    }

    private async Task DownloadAndImportInnerAsync(TransferDescriptor desc, bool resume)
    {
        _receiveCts?.Cancel();
        var cts = new CancellationTokenSource();
        _receiveCts = cts;
        if (!resume)
        {
            _receivedIndices.Clear();
            _receivedFiles.Clear();
            _receivedBytes = 0;
            // 1.0.4: fresh speed meter for this transfer.
            _receiveSpeed.Reset();
            _receiveSpeedText = "";
            _lastReceiveSpeedMs = 0;
        }
        SendToJs(new { type = "receiveState", state = "connecting", message = "Connecting to sender…" });

        PackageManifest? manifest = null;
        for (var attempt = 0; attempt < 3; attempt++)
        {
            try
            {
                manifest = await BridgeClient.DownloadManifestAsync(desc, 5000, cts.Token);
                break;
            }
            catch (Exception ex) when (ex is BridgeClient.DownloadException)
            {
                if (attempt == 2)
                {
                    SendToJs(new { type = "receiveState", state = "failed", message = ex.Message });
                    return;
                }
                await Task.Delay(1000, cts.Token);
            }
        }
        if (manifest == null) return;
        _receiveManifest = manifest;
        if (!resume) _receiveStartMs = NetworkUtil.NowMs();
        lock (_lastReceiveCardMs) { _lastReceiveCardMs.Clear(); }

        // 1.0.5: the "Pair again" QR carries how many leading
        // files the sender has acked (doneCount, Android 2.2.14).
        // Seed them as already done, so this receiver only
        // downloads the rest — even if it was closed and reopened
        // and its in-memory resume state is gone. The sender is
        // the authority on what landed. Clamp to the manifest so
        // a stale count can never skip a file that is actually
        // here. A resume in the same run already has its
        // in-memory set, so it is left alone.
        if (!resume && desc.DoneCount > 0)
        {
            var done = Math.Clamp(desc.DoneCount, 0, manifest.Files.Count);
            for (var i = 0; i < done; i++)
            {
                if (_receivedIndices.Add(i))
                    _receivedFiles.Add((manifest.Files[i].Path, manifest.Files[i].Size));
            }
        }

        // Resume: re-ack what we already have, seed the totals.
        foreach (var idx in _receivedIndices.ToList())
        {
            if (idx >= 0 && idx < manifest.Files.Count)
            {
                _ = BridgeClient.AckAsync(desc, idx);
                _receivedBytes += manifest.Files[idx].Size;
            }
        }
        var totalBytes = manifest.Files.Sum(f => f.Size);
        SendToJs(new
        {
            type = "receiveProgress",
            downloadedBytes = _receivedBytes,
            totalBytes,
            currentIndex = -1,
            currentDownloaded = 0L,
            currentTotal = 0L,
            currentName = "",
            fileCount = manifest.Files.Count,
            speed = _receiveSpeedText,
        });

        // 1.0.3: each sender gets their own folder,
        // Downloads\Bridge\<sender's device name>, so a file from
        // one person never overwrites the same-named file from
        // another. An old sender (no name in the QR) keeps the flat
        // Downloads\Bridge folder.
        var senderFolder = string.IsNullOrWhiteSpace(desc.SenderName)
            ? null : NetworkUtil.SanitizeFolderName(desc.SenderName);
        var destDir = senderFolder == null ? DownloadsDir : Path.Combine(DownloadsDir, senderFolder);
        Directory.CreateDirectory(destDir);
        // 1.0.4: remember where this receive lands, for tap-to-open.
        _receiveDestDir = destDir;
        // 1.0.8: the page builds receiver cards + Files list from
        // the manifest. Already-received indices (resume/doneCount)
        // start in the Files list.
        SendToJs(new
        {
            type = "receiveManifest",
            files = manifest.Files.Select(f => new { path = f.Path, size = f.Size }).ToList(),
            totalBytes,
            destDir,
            doneIndices = _receivedIndices.ToList(),
        });
        // 1.0.8 .part resume: part files are named per index+size
        // and kept. A complete part (crash between download and
        // move) is hash-checked and finished without re-downloading
        // in DownloadOneFileAsync. Only parts that match nothing in
        // this manifest are stale and cleared.
        var liveParts = manifest.Files
            .Select((f, i) => PartName(i, f.Size))
            .ToHashSet(StringComparer.OrdinalIgnoreCase);
        foreach (var stale in Directory.GetFiles(destDir, ".bridge-part-*"))
        {
            if (!liveParts.Contains(Path.GetFileName(stale)))
            {
                try { File.Delete(stale); } catch { }
            }
        }

        // 1.0.7 port (Android 2.3.35): the window is 5 — only 3
        // files downloading at once (not 100% yet), plus 2 extra
        // slots for files at 100% checksumming. Big-file border is
        // 16 MiB. A large file may run alongside one small file
        // (window caps at 2 downloading: 1 big + 1 small) but never
        // alongside another large file; if the next file is large
        // and one is already downloading, wait. At 100% a file
        // moves to a checksumming slot and frees its downloading
        // slot at once (signalled on _downloadedChannel), so the
        // next download starts immediately instead of waiting for
        // the hash check, move and ack. A failed file (3 attempts,
        // connection gone) cancels the rest and offers to pair
        // again.
        const long BigFileBytes = 16L * 1024 * 1024;
        const int MaxDownloading = 3;
        _downloadedChannel = System.Threading.Channels.Channel.CreateUnbounded<int>();
        var channel = _downloadedChannel;
        var pending = new Queue<int>();
        for (var i = 0; i < manifest.Files.Count; i++)
            if (!_receivedIndices.Contains(i)) pending.Enqueue(i);
        var downloading = new HashSet<int>();
        var running = new Dictionary<int, Task<(int Index, bool Ok)>>();
        var disconnected = false;
        while (pending.Count > 0 || running.Count > 0)
        {
            // Fill free downloading slots. Gated on the downloading
            // set alone, deliberately not on total running: a
            // checksumming file uses no bandwidth.
            while (downloading.Count < MaxDownloading && pending.Count > 0)
            {
                if (cts.IsCancellationRequested) break;
                var next = pending.Peek();
                var bigDownloading = downloading.Any(i => manifest.Files[i].Size >= BigFileBytes);
                if (manifest.Files[next].Size >= BigFileBytes)
                {
                    if (!bigDownloading)
                    {
                        pending.Dequeue();
                        downloading.Add(next);
                        running[next] = DownloadOneFileAsync(desc, manifest, next, destDir, totalBytes, cts.Token);
                    }
                    break;
                }
                if (bigDownloading && downloading.Count >= 2) break;
                pending.Dequeue();
                downloading.Add(next);
                running[next] = DownloadOneFileAsync(desc, manifest, next, destDir, totalBytes, cts.Token);
            }
            if (running.Count == 0) break;
            // Wait for the next thing: a download finishing outright,
            // or a file hitting 100% and freeing its slot.
            var waitChannel = channel.Reader.WaitToReadAsync(cts.Token).AsTask();
            var waiters = running.Values.Cast<Task>().Append(waitChannel);
            var finishedTask = await Task.WhenAny(waiters);
            if (finishedTask == waitChannel)
            {
                while (channel.Reader.TryRead(out var doneIndex))
                    downloading.Remove(doneIndex);
                continue;
            }
            var finished = (Task<(int Index, bool Ok)>)finishedTask;
            var (finishedIndex, ok) = await finished;
            running.Remove(finishedIndex);
            downloading.Remove(finishedIndex);
            if (!ok)
            {
                disconnected = true;
                cts.Cancel();
                // Let the in-flight downloads notice the cancel
                // and end before reporting disconnected.
                try { await Task.WhenAll(running.Values); } catch { }
                break;
            }
        }
        if (disconnected) return;
        if (cts.IsCancellationRequested) return;
        // 2.2.60: tell the sender the receiver is fully done —
        // every file verified AND finalised. Until the sender
        // hears this it keeps the connection open, so it cannot
        // kill a receiver still finalising the last file at 100%.
        // 2.3.6 port (Android): retry up to 3 times so one
        // dropped request does not strand the sender.
        for (var attempt = 0; attempt < 3; attempt++)
        {
            if (attempt > 0) await Task.Delay(1000, cts.Token);
            if (await BridgeClient.DoneAsync(desc)) break;
        }
        _receiveFinished = true;
        // 1.0.8: record stats for the You page.
        var duration = _receiveStartMs > 0 ? NetworkUtil.NowMs() - _receiveStartMs : 0;
        var name = manifest.Files.Count == 1
            ? manifest.Files[0].Path
            : $"{manifest.Files.Count} files";
        AppStore.RecordReceived(totalBytes, manifest.Files.Count, duration, name,
            manifest.Files.Count == 1 ? Path.Combine(destDir, manifest.Files[0].Path.Replace('/', Path.DirectorySeparatorChar)) : "");
        SendToJs(new { type = "stats", stats = AppStore.StatsForUi(), storageBytes = StorageUsedBytes() });
        SendToJs(new
        {
            type = "receiveState",
            state = "done",
            message = "",
            files = _receivedFiles.Select(f => new { path = f.Path, size = f.Size }).ToList(),
            totalBytes,
            destDir,
        });
    }

    /// <summary>2.3.8: one file of the sliding window. Returns false
    /// only when the connection is lost (3 failed attempts). Done,
    /// deduped, skipped, or cancelled all return true so the window
    /// keeps going; the caller checks the token for cancellation.
    /// The dedup guard, the 3-attempt download, the hash check, the
    /// checked move, the ack and the per-file events are the same
    /// as the old sequential loop — only now several of these run
    /// at once, so the shared receive state is guarded by
    /// _receiveLock and overall progress is received + in-flight.
    /// </summary>
    private async Task<(int Index, bool Ok)> DownloadOneFileAsync(
        TransferDescriptor desc, PackageManifest manifest, int index,
        string destDir, long totalBytes, CancellationToken ct)
    {
        var entry = manifest.Files[index];
        if (!NetworkUtil.IsPathInside(destDir, entry.Path)) return (index, true);
        try
        {
            // 1.0.5: keep-alive before the file, so the sender
            // knows this receiver is still there between files.
            _ = BridgeClient.PingAsync(desc);
            // 1.0.5: literal-duplicate guard. The ack for a file
            // can be lost after the file itself landed 100%, so
            // the sender still lists it as unsent. If this exact
            // file (same name, same size, same hash) is already
            // on disk, mark it done and ack it instead of
            // downloading it again or saving a "(1)" copy.
            // 1.0.8 dedup progress: show the checking card while
            // the existing file is hashed, so a big dedup does not
            // look like a stall.
            if (!string.IsNullOrEmpty(entry.XxHash))
            {
                var existingPath = Path.Combine(destDir, entry.Path.Replace('/', Path.DirectorySeparatorChar));
                var existing = new FileInfo(existingPath);
                if (existing.Exists && existing.Length == entry.Size)
                {
                    SendToJs(new
                    {
                        type = "receiveCard", index, path = entry.Path,
                        downloaded = entry.Size, total = entry.Size, state = "checking",
                    });
                    string existingHash = "";
                    try { existingHash = NetworkUtil.XxHashFile(existingPath); } catch { }
                    if (existingHash == entry.XxHash)
                    {
                        lock (_receiveLock)
                        {
                            _receivedIndices.Add(index);
                            _receivedBytes += entry.Size;
                            _receivedFiles.Add((entry.Path, entry.Size));
                        }
                        _ = BridgeClient.AckAsync(desc, index);
                        long received;
                        lock (_receiveLock) { received = _receivedBytes; }
                        SendToJs(new
                        {
                            type = "receiveProgress",
                            downloadedBytes = received,
                            totalBytes,
                            currentIndex = index,
                            currentDownloaded = entry.Size,
                            currentTotal = entry.Size,
                            currentName = entry.Path,
                            fileCount = manifest.Files.Count,
                            speed = _receiveSpeedText,
                        });
                        SendToJs(new { type = "receiveFileDone", index, path = entry.Path, size = entry.Size });
                        return (index, true);
                    }
                }
            }
            // 1.0.3: if this name already exists in the sender's
            // folder, save as "name (1)", " (2)", … instead of
            // overwriting the earlier file.
            var outPath = NetworkUtil.UniqueDestination(destDir, entry.Path);
            var savedPath = Path.GetRelativePath(destDir, outPath)
                .Replace(Path.DirectorySeparatorChar, '/');
            Directory.CreateDirectory(Path.GetDirectoryName(outPath)!);
            var tmpPath = Path.Combine(destDir, PartName(index, entry.Size));
            // 1.0.8 .part resume: a complete part from an
            // interrupted receive (crash/close between download and
            // move) finishes here after a hash check, with no
            // re-download. An incomplete part is overwritten by
            // the download below (the protocol has no ranges).
            var partInfo = new FileInfo(tmpPath);
            if (partInfo.Exists && partInfo.Length == entry.Size && !string.IsNullOrEmpty(entry.XxHash))
            {
                SendToJs(new
                {
                    type = "receiveCard", index, path = entry.Path,
                    downloaded = entry.Size, total = entry.Size, state = "checking",
                });
                string partHash = "";
                try { partHash = NetworkUtil.XxHashFile(tmpPath); } catch { }
                if (partHash == entry.XxHash)
                {
                    MoveFileChecked(tmpPath, outPath, entry.Size);
                    _downloadedChannel?.Writer.TryWrite(index);
                    lock (_receiveLock)
                    {
                        _receivedIndices.Add(index);
                        _receivedBytes += entry.Size;
                        _receivedFiles.Add((savedPath, entry.Size));
                    }
                    _ = BridgeClient.AckAsync(desc, index);
                    SendToJs(new { type = "receiveFileDone", index, path = savedPath, size = entry.Size });
                    return (index, true);
                }
            }
            var ok = false;
            for (var attempt = 0; attempt < 3; attempt++)
            {
                try
                {
                    lock (_receiveLock) { _inFlight[index] = 0; }
                    var hash = await BridgeClient.DownloadFileAsync(desc, index, tmpPath, expectedSize: entry.Size, onProgress:
                        (done, total) =>
                        {
                            // 1.0.4: live speed and ETA, once a second.
                            var nowMs = NetworkUtil.NowMs();
                            long overall;
                            lock (_receiveLock)
                            {
                                _inFlight[index] = done;
                                overall = _receivedBytes + _inFlight.Values.Sum();
                            }
                            _receiveSpeed.Add(nowMs, overall);
                            if (nowMs - _lastReceiveSpeedMs >= 1000 || overall >= totalBytes)
                            {
                                _lastReceiveSpeedMs = nowMs;
                                _receiveSpeedText = NetworkUtil.FormatSpeedLine(overall, totalBytes, _receiveSpeed.BytesPerSecond());
                            }
                            SendToJs(new
                            {
                                type = "receiveProgress",
                                downloadedBytes = overall,
                                totalBytes,
                                currentIndex = index,
                                currentDownloaded = done,
                                currentTotal = total,
                                currentName = entry.Path,
                                fileCount = manifest.Files.Count,
                                speed = _receiveSpeedText,
                            });
                            // 1.0.8: per-file card, throttled
                            // 50ms, 100% immediate.
                            lock (_lastReceiveCardMs)
                            {
                                var last = _lastReceiveCardMs.GetValueOrDefault(index);
                                if (done >= total || nowMs - last >= 50)
                                {
                                    _lastReceiveCardMs[index] = nowMs;
                                    SendToJs(new
                                    {
                                        type = "receiveCard", index, path = entry.Path,
                                        downloaded = done, total,
                                        state = done >= total ? "checking" : "downloading",
                                    });
                                }
                            }
                        }, ct: ct);
                    // 1.0.7: 100% reached. Free the downloading
                    // slot now; hash compare, move and ack happen
                    // in a checksumming slot while the next file
                    // already downloads.
                    _downloadedChannel?.Writer.TryWrite(index);
                    if (hash != entry.XxHash) throw new BridgeClient.DownloadException("Hash mismatch, retrying");
                    // Checked move: File.Move across volumes fails, so
                    // copy + delete is the fallback (Android 1.0.15
                    // lesson: an unchecked move silently loses files).
                    MoveFileChecked(tmpPath, outPath, entry.Size);
                    ok = true;
                    break;
                }
                catch (Exception ex) when (ex is BridgeClient.DownloadException or OperationCanceledException)
                {
                    if (ct.IsCancellationRequested) return (index, true);
                    if (attempt == 2)
                    {
                        SendToJs(new
                        {
                            type = "receiveState",
                            state = "disconnected",
                            message = $"Connection lost while receiving {entry.Path}.",
                        });
                        return (index, false);
                    }
                    await Task.Delay(1000, ct);
                }
            }
            lock (_receiveLock) { _inFlight.Remove(index); }
            if (!ok) return (index, true);
            lock (_receiveLock)
            {
                _receivedIndices.Add(index);
                _receivedBytes += entry.Size;
                _receivedFiles.Add((savedPath, entry.Size));
            }
            _ = BridgeClient.AckAsync(desc, index);
            SendToJs(new { type = "receiveFileDone", index, path = savedPath, size = entry.Size });
            return (index, true);
        }
        catch (OperationCanceledException)
        {
            return (index, true);
        }
    }

    private static void MoveFileChecked(string tmpPath, string outPath, long expectedSize)
    {
        try
        {
            File.Move(tmpPath, outPath, overwrite: true);
        }
        catch
        {
            using (var input = File.OpenRead(tmpPath))
            using (var output = File.Create(outPath))
            {
                var buf = new byte[1024 * 1024];
                int n;
                while ((n = input.Read(buf, 0, buf.Length)) > 0) output.Write(buf, 0, n);
            }
            try { File.Delete(tmpPath); } catch { }
        }
        var info = new FileInfo(outPath);
        if (!info.Exists || info.Length != expectedSize)
            throw new IOException("Could not save " + outPath);
    }

    /// <summary>1.0.8: deterministic part-file name, so an
    /// interrupted receive can finish a complete part instead of
    /// re-downloading it.</summary>
    private static string PartName(int index, long size) => $".bridge-part-{index}-{size}";

    private void CancelReceive()
    {
        _receiveCts?.Cancel();
        _receivedIndices.Clear();
        _receivedFiles.Clear();
        _receivedBytes = 0;
        _receiveDesc = null;
        SendToJs(new { type = "receiveState", state = "scanning", message = "" });
    }
}
