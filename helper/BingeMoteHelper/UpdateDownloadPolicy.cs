namespace BingeMoteHelper;

/// <summary>The shared asset-origin rule, checked before each manually followed hop.</summary>
internal static class UpdateDownloadPolicy
{
    internal static bool IsTrusted(string address) =>
        Uri.TryCreate(address, UriKind.Absolute, out var uri) &&
        uri.Scheme == Uri.UriSchemeHttps && uri.IsDefaultPort && uri.UserInfo.Length == 0 &&
        (uri.IdnHost.Equals("github.com", StringComparison.OrdinalIgnoreCase) ||
         uri.IdnHost.EndsWith(".githubusercontent.com", StringComparison.OrdinalIgnoreCase));
}
