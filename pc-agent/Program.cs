using System.Diagnostics;
using System.Net.Http.Headers;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using LibreHardwareMonitor.Hardware;
using Microsoft.Win32;

namespace TauluPcAgent;

sealed class Config
{
    public string TvUrl { get; set; } = "http://192.168.1.50:8787";
    public string PushKey { get; set; } = "";
    public int IntervalMs { get; set; } = 5000;
    public string HostName { get; set; } = Environment.MachineName;
    public bool UsageFallback { get; set; } = true;
    public int UsageIntervalSec { get; set; } = 180;
}

/**
 * Oyun dostu düşük yük donanım okuyucu:
 * - CPU %   : Win32 GetSystemTimes (~1 µs, sürücüsüz)
 * - RAM     : Win32 GlobalMemoryStatusEx (~1 µs, sürücüsüz)
 * - CPU/GPU : LibreHardwareMonitorLib (yalnızca tek CPU + tek GPU düğümü, sensör referansları önbellekli)
 * - Alt süreç (nvidia-smi.exe vb.) ASLA başlatmaz -> oyunlarda micro-stutter / FPS düşüşü oluşturmaz.
 */
sealed class HardwareReader : IDisposable
{
    private readonly Computer _computer;
    private readonly IHardware? _cpuHw;
    private readonly IHardware? _gpuHw;
    private readonly ISensor? _cpuTempSensor;
    private readonly ISensor? _gpuLoadSensor;
    private readonly ISensor? _gpuTempSensor;
    private readonly ISensor? _vramUsedSensor;
    private readonly ISensor? _vramTotalSensor;
    private readonly string _cpuName = "";
    private readonly string _gpuName = "";

    private ulong _prevIdle, _prevKernel, _prevUser;
    private bool _hasCpuSample;

    public HardwareReader()
    {
        // İlk CPU zaman örneğini al
        TryReadSystemTimes(out _prevIdle, out _prevKernel, out _prevUser);
        _hasCpuSample = _prevKernel + _prevUser > 0;

        _computer = new Computer
        {
            IsCpuEnabled = true,
            IsGpuEnabled = true,
            IsMemoryEnabled = false,       // Win32 GlobalMemoryStatusEx ile çok daha hafif
            IsMotherboardEnabled = false,
            IsStorageEnabled = false,
            IsNetworkEnabled = false,
            IsControllerEnabled = false,
            IsBatteryEnabled = false,
            IsPsuEnabled = false
        };

        try
        {
            _computer.Open();
            foreach (var hw in _computer.Hardware)
            {
                if (hw.HardwareType == HardwareType.Cpu && _cpuHw == null)
                {
                    _cpuHw = hw;
                    _cpuName = ShortCpu(hw.Name);
                    hw.Update();
                    _cpuTempSensor = PickCpuTempSensor(hw);
                }
                else if (hw.HardwareType is HardwareType.GpuNvidia or HardwareType.GpuAmd or HardwareType.GpuIntel && _gpuHw == null)
                {
                    _gpuHw = hw;
                    _gpuName = ShortGpu(hw.Name);
                    hw.Update();
                    foreach (var s in hw.Sensors)
                    {
                        if (s.SensorType == SensorType.Load && s.Name.Equals("GPU Core", StringComparison.OrdinalIgnoreCase))
                            _gpuLoadSensor = s;
                        else if (s.SensorType == SensorType.Temperature &&
                                 (s.Name.Equals("GPU Core", StringComparison.OrdinalIgnoreCase) ||
                                  s.Name.Equals("GPU Temperature", StringComparison.OrdinalIgnoreCase)))
                            _gpuTempSensor ??= s;
                        else if (s.SensorType == SensorType.SmallData && s.Name.Equals("GPU Memory Used", StringComparison.OrdinalIgnoreCase))
                            _vramUsedSensor = s;
                        else if (s.SensorType == SensorType.SmallData && s.Name.Equals("GPU Memory Total", StringComparison.OrdinalIgnoreCase))
                            _vramTotalSensor = s;
                    }
                }
            }
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine("[warn] LibreHardwareMonitor open failed: " + ex.Message);
        }
    }

    private static ISensor? PickCpuTempSensor(IHardware cpu)
    {
        ISensor? fallback = null;
        foreach (var s in cpu.Sensors)
        {
            if (s.SensorType != SensorType.Temperature) continue;
            var n = s.Name;
            if (n.Contains("Tctl/Tdie", StringComparison.OrdinalIgnoreCase) ||
                n.Contains("CPU Package", StringComparison.OrdinalIgnoreCase) ||
                n.Equals("Package", StringComparison.OrdinalIgnoreCase))
                return s;
            if (fallback == null && (n.Contains("Tdie", StringComparison.OrdinalIgnoreCase) ||
                                     n.Contains("Core Average", StringComparison.OrdinalIgnoreCase) ||
                                     n.Contains("CCD1", StringComparison.OrdinalIgnoreCase)))
                fallback = s;
        }
        return fallback;
    }

    public string SampleJson(string hostName)
    {
        var cpuPct = ReadCpuPercent();
        double? cpuTemp = null;
        if (_cpuHw != null && _cpuTempSensor != null)
        {
            try
            {
                _cpuHw.Update();
                var v = _cpuTempSensor.Value;
                if (v.HasValue && !float.IsNaN(v.Value) && v.Value > 1f) cpuTemp = v.Value;
            }
            catch { }
        }

        double? gpuPct = null, gpuTemp = null, vramUsed = null, vramTotal = null;
        if (_gpuHw != null)
        {
            try
            {
                _gpuHw.Update();
                if (_gpuLoadSensor?.Value is float gl && !float.IsNaN(gl)) gpuPct = gl;
                if (_gpuTempSensor?.Value is float gt && !float.IsNaN(gt) && gt > 1f) gpuTemp = gt;
                if (_vramUsedSensor?.Value is float vu && !float.IsNaN(vu)) vramUsed = vu / 1024.0;
                if (_vramTotalSensor?.Value is float vt && !float.IsNaN(vt)) vramTotal = vt / 1024.0;
            }
            catch { }
        }

        TryWin32Memory(out var memPct, out var memUsed, out var memTotal);

        using var ms = new MemoryStream(256);
        using (var w = new Utf8JsonWriter(ms))
        {
            w.WriteStartObject();
            w.WriteString("host", hostName);
            w.WriteNumber("uptimeSec", Environment.TickCount64 / 1000);

            w.WriteStartObject("cpu");
            if (cpuPct.HasValue) w.WriteNumber("percent", Math.Round(cpuPct.Value));
            if (cpuTemp.HasValue) w.WriteNumber("temp", Math.Round(cpuTemp.Value, 1));
            if (!string.IsNullOrEmpty(_cpuName)) w.WriteString("name", _cpuName);
            w.WriteEndObject();

            if (memTotal > 0)
            {
                w.WriteStartObject("memory");
                w.WriteNumber("percent", Math.Round(memPct));
                w.WriteNumber("usedGb", Math.Round(memUsed, 1));
                w.WriteNumber("totalGb", Math.Round(memTotal, 1));
                w.WriteEndObject();
            }

            if (gpuPct.HasValue || gpuTemp.HasValue)
            {
                w.WriteStartObject("gpu");
                if (gpuPct.HasValue) w.WriteNumber("percent", Math.Round(gpuPct.Value));
                if (gpuTemp.HasValue) w.WriteNumber("temp", Math.Round(gpuTemp.Value, 1));
                if (vramUsed.HasValue) w.WriteNumber("vramUsedGb", Math.Round(vramUsed.Value, 1));
                if (vramTotal.HasValue) w.WriteNumber("vramTotalGb", Math.Round(vramTotal.Value, 1));
                if (!string.IsNullOrEmpty(_gpuName)) w.WriteString("name", _gpuName);
                w.WriteEndObject();
            }

            w.WriteEndObject();
        }
        return Encoding.UTF8.GetString(ms.ToArray());
    }

    private double? ReadCpuPercent()
    {
        if (!TryReadSystemTimes(out var idle, out var kernel, out var user)) return null;
        if (!_hasCpuSample)
        {
            _prevIdle = idle; _prevKernel = kernel; _prevUser = user; _hasCpuSample = true;
            return null;
        }
        var dIdle = idle - _prevIdle;
        var dKernel = kernel - _prevKernel;
        var dUser = user - _prevUser;
        _prevIdle = idle; _prevKernel = kernel; _prevUser = user;
        var total = dKernel + dUser;
        if (total == 0) return 0;
        var busy = total > dIdle ? total - dIdle : 0;
        return Math.Clamp((double)busy * 100.0 / total, 0.0, 100.0);
    }

    private static string ShortCpu(string name) =>
        name.Replace("AMD ", "", StringComparison.OrdinalIgnoreCase)
            .Replace("Intel(R) Core(TM) ", "", StringComparison.OrdinalIgnoreCase)
            .Replace(" 6-Core Processor", "", StringComparison.OrdinalIgnoreCase)
            .Replace(" 8-Core Processor", "", StringComparison.OrdinalIgnoreCase)
            .Replace(" Processor", "", StringComparison.OrdinalIgnoreCase)
            .Trim();

    private static string ShortGpu(string name) =>
        name.Replace("NVIDIA GeForce ", "", StringComparison.OrdinalIgnoreCase)
            .Replace("AMD Radeon ", "", StringComparison.OrdinalIgnoreCase)
            .Trim();

    [StructLayout(LayoutKind.Sequential)]
    private struct FILETIME { public uint dwLowDateTime; public uint dwHighDateTime; }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetSystemTimes(out FILETIME idle, out FILETIME kernel, out FILETIME user);

    private static ulong ToU64(FILETIME ft) => ((ulong)ft.dwHighDateTime << 32) | ft.dwLowDateTime;

    private static bool TryReadSystemTimes(out ulong idle, out ulong kernel, out ulong user)
    {
        if (!GetSystemTimes(out var i, out var k, out var u)) { idle = kernel = user = 0; return false; }
        idle = ToU64(i); kernel = ToU64(k); user = ToU64(u);
        return true;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Auto)]
    private struct MEMORYSTATUSEX
    {
        public uint dwLength;
        public uint dwMemoryLoad;
        public ulong ullTotalPhys;
        public ulong ullAvailPhys;
        public ulong ullTotalPageFile;
        public ulong ullAvailPageFile;
        public ulong ullTotalVirtual;
        public ulong ullAvailVirtual;
        public ulong ullAvailExtendedVirtual;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Auto, SetLastError = true)]
    private static extern bool GlobalMemoryStatusEx(ref MEMORYSTATUSEX lpBuffer);

    private static bool TryWin32Memory(out double pct, out double usedGb, out double totalGb)
    {
        var st = new MEMORYSTATUSEX { dwLength = (uint)Marshal.SizeOf<MEMORYSTATUSEX>() };
        if (!GlobalMemoryStatusEx(ref st) || st.ullTotalPhys == 0)
        {
            pct = usedGb = totalGb = 0;
            return false;
        }
        const double GB = 1024.0 * 1024.0 * 1024.0;
        totalGb = st.ullTotalPhys / GB;
        usedGb = (st.ullTotalPhys - st.ullAvailPhys) / GB;
        pct = st.dwMemoryLoad;
        return true;
    }

    public void Dispose()
    {
        try { _computer.Close(); } catch { }
    }
}

sealed class UsageBackupSync
{
    private readonly HttpClient _http;
    private readonly string _baseUrl;
    private readonly string _pushKey;
    private DateTimeOffset _claudeBackoffUntil = DateTimeOffset.MinValue;

    public UsageBackupSync(HttpClient http, string baseUrl, string pushKey)
    {
        _http = http;
        _baseUrl = baseUrl.TrimEnd('/');
        _pushKey = pushKey;
    }

    public async Task SyncIfNeededAsync(CancellationToken ct)
    {
        bool needClaude = true, needCodex = true;
        try
        {
            using var res = await _http.GetAsync($"{_baseUrl}/api/usage/status?k={Uri.EscapeDataString(_pushKey)}", ct);
            if (res.IsSuccessStatusCode)
            {
                var j = JsonNode.Parse(await res.Content.ReadAsStringAsync(ct))?.AsObject();
                needClaude = NeedsBackup(j?["claude"]?.AsObject());
                needCodex = NeedsBackup(j?["codex"]?.AsObject());
            }
        }
        catch { return; }

        if (!needClaude && !needCodex) return;

        var payload = new JsonObject();
        if (needClaude)
        {
            var c = await TryFetchLocalClaudeAsync(ct);
            if (c != null) payload["claude"] = c;
        }
        if (needCodex)
        {
            var x = await TryFetchLocalCodexAsync(ct);
            if (x != null) payload["codex"] = x;
        }
        if (payload.Count == 0) return;

        try
        {
            var url = $"{_baseUrl}/api/usage/push?k={Uri.EscapeDataString(_pushKey)}";
            using var content = new StringContent(payload.ToJsonString(), Encoding.UTF8, "application/json");
            await _http.PostAsync(url, content, ct);
        }
        catch { }
    }

    private static bool NeedsBackup(JsonObject? st)
    {
        if (st == null) return true;
        var configured = st["configured"]?.GetValue<bool>() ?? false;
        var ok = st["ok"]?.GetValue<bool>() ?? false;
        var source = st["source"]?.GetValue<string>() ?? "";
        if (configured && ok && source == "direct") return false;
        return true;
    }

    private async Task<JsonObject?> TryFetchLocalClaudeAsync(CancellationToken ct)
    {
        try
        {
            if (DateTimeOffset.UtcNow < _claudeBackoffUntil) return null;
            var path = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".claude", ".credentials.json");
            if (!File.Exists(path)) return null;
            var j = JsonNode.Parse(await File.ReadAllTextAsync(path, ct))?.AsObject();
            var oauth = j?["claudeAiOauth"]?.AsObject();
            var tok = oauth?["accessToken"]?.GetValue<string>();
            var exp = oauth?["expiresAt"]?.GetValue<long>() ?? 0;
            if (string.IsNullOrEmpty(tok) || (exp > 0 && DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() >= exp - 60_000))
                return null;

            using var req = new HttpRequestMessage(HttpMethod.Get, "https://api.anthropic.com/api/oauth/usage");
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", tok);
            req.Headers.TryAddWithoutValidation("anthropic-beta", "oauth-2025-04-20");
            req.Headers.TryAddWithoutValidation("User-Agent", "claude-cli/2.1.329 (external, cli)");
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
            using var res = await _http.SendAsync(req, ct);
            if ((int)res.StatusCode == 429)
            {
                var delta = res.Headers.RetryAfter?.Delta;
                var sec = delta.HasValue ? Math.Clamp(delta.Value.TotalSeconds, 600, 3600) : 600;
                _claudeBackoffUntil = DateTimeOffset.UtcNow.AddSeconds(sec);
                return null;
            }
            if (!res.IsSuccessStatusCode) return null;
            var obj = JsonNode.Parse(await res.Content.ReadAsStringAsync(ct))?.AsObject();
            var plan = oauth?["subscriptionType"]?.GetValue<string>();
            if (obj != null && !string.IsNullOrEmpty(plan)) obj["plan"] = plan;
            return obj;
        }
        catch { return null; }
    }

    private async Task<JsonObject?> TryFetchLocalCodexAsync(CancellationToken ct)
    {
        try
        {
            var path = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".codex", "auth.json");
            if (!File.Exists(path)) return null;
            var j = JsonNode.Parse(await File.ReadAllTextAsync(path, ct))?.AsObject();
            var tokens = j?["tokens"]?.AsObject();
            var tok = tokens?["access_token"]?.GetValue<string>();
            var acc = tokens?["account_id"]?.GetValue<string>();
            if (string.IsNullOrEmpty(tok)) return null;

            using var req = new HttpRequestMessage(HttpMethod.Get, "https://chatgpt.com/backend-api/wham/usage");
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", tok);
            if (!string.IsNullOrEmpty(acc)) req.Headers.TryAddWithoutValidation("ChatGPT-Account-Id", acc);
            req.Headers.TryAddWithoutValidation("User-Agent", "codex-cli/0.1.0");
            req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
            using var res = await _http.SendAsync(req, ct);
            if (!res.IsSuccessStatusCode) return null;
            var obj = JsonNode.Parse(await res.Content.ReadAsStringAsync(ct))?.AsObject();
            if (obj == null) return null;

            try
            {
                using var rcReq = new HttpRequestMessage(HttpMethod.Get, "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits");
                rcReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", tok);
                if (!string.IsNullOrEmpty(acc)) rcReq.Headers.TryAddWithoutValidation("ChatGPT-Account-Id", acc);
                rcReq.Headers.TryAddWithoutValidation("User-Agent", "codex-cli/0.1.0");
                rcReq.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
                using var rcRes = await _http.SendAsync(rcReq, ct);
                if (rcRes.IsSuccessStatusCode)
                {
                    var rcObj = JsonNode.Parse(await rcRes.Content.ReadAsStringAsync(ct))?.AsObject();
                    if (rcObj != null) obj["reset_credits_detail"] = rcObj;
                }
            }
            catch { }

            return obj;
        }
        catch { return null; }
    }
}

internal static class Program
{
    private static readonly JsonSerializerOptions JsonOpts = new() { PropertyNameCaseInsensitive = true };

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_POWER_THROTTLING_STATE
    {
        public uint Version;
        public uint ControlMask;
        public uint StateMask;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetProcessInformation(IntPtr hProcess, int ProcessInformationClass, ref PROCESS_POWER_THROTTLING_STATE info, int size);

    /** Windows 11 Verimlilik Modu (EcoQoS) + Idle öncelik: oyun thread'lerinin önüne asla geçmez. */
    private static void EnableEfficiencyMode()
    {
        try
        {
            using var cur = Process.GetCurrentProcess();
            cur.PriorityClass = ProcessPriorityClass.Idle;
            var state = new PROCESS_POWER_THROTTLING_STATE { Version = 1, ControlMask = 1, StateMask = 1 };
            SetProcessInformation(cur.Handle, 4, ref state, Marshal.SizeOf<PROCESS_POWER_THROTTLING_STATE>());
        }
        catch { }
        try { Thread.CurrentThread.Priority = ThreadPriority.Lowest; } catch { }
    }

    private static async Task<int> Main(string[] args)
    {
        EnableEfficiencyMode();

        var once = args.Any(a => a.Equals("--once", StringComparison.OrdinalIgnoreCase));
        var dryRun = args.Any(a => a.Equals("--dry-run", StringComparison.OrdinalIgnoreCase));
        var cfgPath = FindConfigPath(args);
        var cfg = LoadConfig(cfgPath);

        if (!dryRun && string.IsNullOrWhiteSpace(cfg.PushKey))
        {
            Console.Error.WriteLine($"Hata: pushKey eksik ({cfgPath}). install-task.ps1 çalıştırın veya config.json'a pushKey yazın.");
            return 2;
        }

        using var reader = new HardwareReader();
        using var handler = new SocketsHttpHandler { PooledConnectionLifetime = TimeSpan.FromMinutes(10) };
        using var http = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(4) };
        using var usageHttp = new HttpClient { Timeout = TimeSpan.FromSeconds(15) };

        // İlk donanım keşfinin geçici nesnelerini temizle -> düşük RAM tüketimi
        GC.Collect(2, GCCollectionMode.Optimized, false);

        if (dryRun)
        {
            await Task.Delay(400);
            var json = reader.SampleJson(cfg.HostName);
            Console.WriteLine(JsonNode.Parse(json)!.ToJsonString(new JsonSerializerOptions { WriteIndented = true }));
            return 0;
        }

        var baseUrl = cfg.TvUrl.TrimEnd('/');
        var metricsUrl = $"{baseUrl}/api/pc/metrics?k={Uri.EscapeDataString(cfg.PushKey)}";
        var offlineUrl = $"{baseUrl}/api/pc/offline?k={Uri.EscapeDataString(cfg.PushKey)}";

        using var cts = new CancellationTokenSource();
        var offlineSent = 0;

        void SendOfflineSync()
        {
            if (Interlocked.Exchange(ref offlineSent, 1) != 0) return;
            try
            {
                using var c = new HttpClient { Timeout = TimeSpan.FromSeconds(2) };
                c.PostAsync(offlineUrl, new StringContent("{}", Encoding.UTF8, "application/json")).GetAwaiter().GetResult();
            }
            catch { }
        }

        if (!once)
        {
            Console.CancelKeyPress += (_, e) => { e.Cancel = true; cts.Cancel(); SendOfflineSync(); };
            AppDomain.CurrentDomain.ProcessExit += (_, _) => SendOfflineSync();
            try { SystemEvents.SessionEnding += (_, _) => { cts.Cancel(); SendOfflineSync(); }; } catch { }
        }

        var backupSync = cfg.UsageFallback ? new UsageBackupSync(usageHttp, baseUrl, cfg.PushKey) : null;
        var nextUsageAt = once ? DateTimeOffset.UtcNow : DateTimeOffset.UtcNow.AddSeconds(4);

        if (!once) await Task.Delay(500, cts.Token).ContinueWith(_ => { });

        var interval = Math.Max(2000, cfg.IntervalMs);
        var lastOk = false;

        Console.WriteLine($"TauluPcAgent başladı (Verimlilik Modu) -> {baseUrl} ({cfg.HostName}, {interval}ms)");

        while (!cts.IsCancellationRequested)
        {
            try
            {
                var json = reader.SampleJson(cfg.HostName);
                using var body = new StringContent(json, Encoding.UTF8, "application/json");
                using var res = await http.PostAsync(metricsUrl, body, cts.Token);
                if (res.IsSuccessStatusCode)
                {
                    if (!lastOk) { Console.WriteLine("[ok] TV bağlantısı kuruldu."); lastOk = true; }
                }
                else
                {
                    if (lastOk) Console.Error.WriteLine($"[warn] TV HTTP {(int)res.StatusCode}");
                    lastOk = false;
                }
            }
            catch (OperationCanceledException) { break; }
            catch (Exception ex)
            {
                if (lastOk) Console.Error.WriteLine("[warn] TV erişilemiyor: " + ex.Message);
                lastOk = false;
            }

            if (backupSync != null && DateTimeOffset.UtcNow >= nextUsageAt)
            {
                nextUsageAt = DateTimeOffset.UtcNow.AddSeconds(Math.Max(60, cfg.UsageIntervalSec));
                if (once) await backupSync.SyncIfNeededAsync(cts.Token);
                else _ = backupSync.SyncIfNeededAsync(cts.Token);
            }

            if (once) break;
            try { await Task.Delay(interval, cts.Token); }
            catch (OperationCanceledException) { break; }
        }

        if (!once) SendOfflineSync();
        return 0;
    }

    private static string FindConfigPath(string[] args)
    {
        for (var i = 0; i < args.Length - 1; i++)
            if (args[i] is "-c" or "--config") return args[i + 1];
        var nextToExe = Path.Combine(AppContext.BaseDirectory, "config.json");
        if (File.Exists(nextToExe)) return nextToExe;
        return Path.Combine(Environment.CurrentDirectory, "config.json");
    }

    private static Config LoadConfig(string path)
    {
        var cfg = new Config();
        if (File.Exists(path))
        {
            try
            {
                var raw = File.ReadAllText(path).TrimStart('\uFEFF');
                var parsed = JsonSerializer.Deserialize<Config>(raw, JsonOpts);
                if (parsed != null) cfg = parsed;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine("[warn] config.json okunamadı: " + ex.Message);
            }
        }
        var envUrl = Environment.GetEnvironmentVariable("TAULU_TV_URL");
        var envKey = Environment.GetEnvironmentVariable("TAULU_PUSH_KEY");
        if (!string.IsNullOrWhiteSpace(envUrl)) cfg.TvUrl = envUrl.Trim();
        if (!string.IsNullOrWhiteSpace(envKey)) cfg.PushKey = envKey.Trim();
        return cfg;
    }
}
