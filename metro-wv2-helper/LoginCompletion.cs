using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;
using System.Text.Json;
using System.Threading;

namespace MetroWv2Helper
{
    internal record YouTubeCredentials(string cookie, string visitorData, string dataSyncId, string authUser);

    internal sealed class LoginCompletion
    {
        private int _claimed;
        public bool IsCompleted => Volatile.Read(ref _claimed) != 0;

        public bool TryWrite<T>(T payload, Action<T> write)
        {
            if (Interlocked.CompareExchange(ref _claimed, 1, 0) != 0) return false;
            try
            {
                write(payload);
                return true;
            }
            catch
            {
                Volatile.Write(ref _claimed, 0);
                throw;
            }
        }

        public static string? ValidateProxyServer(string? value)
        {
            if (string.IsNullOrWhiteSpace(value)) return null;
            var trimmed = value.Trim();
            if (trimmed.Any(ch => char.IsWhiteSpace(ch) || char.IsControl(ch)))
                throw new ArgumentException("Proxy server must not contain whitespace or control characters");
            if (!Uri.TryCreate(trimmed, UriKind.Absolute, out var uri))
                throw new ArgumentException("Invalid proxy server URI");
            var scheme = uri.Scheme.ToLowerInvariant();
            if (scheme != "http" && scheme != "https" && scheme != "socks5")
                throw new ArgumentException("Unsupported proxy scheme");
            var authorityText = trimmed.Substring(scheme.Length + 3).TrimEnd('/');
            var colonIndex = authorityText.LastIndexOf(':');
            if (colonIndex <= 0 || colonIndex + 1 >= authorityText.Length ||
                !int.TryParse(authorityText.AsSpan(colonIndex + 1), NumberStyles.None, CultureInfo.InvariantCulture, out var explicitPort) ||
                explicitPort is < 1 or > 65535)
                throw new ArgumentException("Proxy host and port are required");
            if (string.IsNullOrEmpty(uri.Host) || uri.Port != explicitPort)
                throw new ArgumentException("Proxy host and port are required");
            if (!string.IsNullOrEmpty(uri.UserInfo) || !string.IsNullOrEmpty(uri.Query) || !string.IsNullOrEmpty(uri.Fragment))
                throw new ArgumentException("Proxy URI must not include credentials, query, or fragment");
            if (!string.IsNullOrEmpty(uri.AbsolutePath) && uri.AbsolutePath != "/")
                throw new ArgumentException("Proxy URI must not include a path");
            var host = uri.HostNameType == UriHostNameType.IPv6 && !uri.Host.StartsWith("[", StringComparison.Ordinal)
                ? $"[{uri.Host}]"
                : uri.Host;
            return $"{scheme}://{host}:{uri.Port}";
        }

        public static YouTubeCredentials? ReadYouTubeCredentials(IReadOnlyDictionary<string, string> cookies, string snapshot)
        {
            if (!new[] { "SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID" }
                .Any(name => cookies.TryGetValue(name, out var value) && !string.IsNullOrWhiteSpace(value))) return null;
            try
            {
                using var document = JsonDocument.Parse(snapshot);
                var root = document.RootElement;
                if (root.ValueKind != JsonValueKind.Object) return null;
                string? Read(string name) => root.TryGetProperty(name, out var value) && value.ValueKind == JsonValueKind.String
                    ? value.GetString() : null;
                var visitor = Read("visitorData");
                var dataSyncId = Read("dataSyncId")?.Split("||", StringSplitOptions.RemoveEmptyEntries).FirstOrDefault() ?? string.Empty;
                var authUser = Read("authUser");
                if (string.IsNullOrWhiteSpace(visitor) ||
                    !int.TryParse(authUser, NumberStyles.None, CultureInfo.InvariantCulture, out var index) || index < 0) return null;
                return new YouTubeCredentials(string.Join("; ", cookies.Select(kv => $"{kv.Key}={kv.Value}")), visitor, dataSyncId, authUser!);
            }
            catch (JsonException)
            {
                return null;
            }
        }
    }
}
