using System.Net;
using Xunit;

namespace BingeMoteHelper.Tests;

/// <summary>Common subtitle-route assertions; each host fixture owns listener setup, credentials, and cleanup.</summary>
internal static class SubtitleRouteContract
{
    internal static async Task AssertRequiresToken(HttpClient client, string baseUrl)
    {
        foreach (var path in new[] { "list", "media", "load", "select" })
        {
            using var denied = await client.GetAsync(baseUrl + path);
            Assert.Equal(HttpStatusCode.Unauthorized, denied.StatusCode);
        }
    }

    internal static async Task AssertMethods(HttpClient client, string baseUrl, string tokenHeader, string token)
    {
        client.DefaultRequestHeaders.Add(tokenHeader, token);
        foreach (var path in new[] { "load", "select" })
        {
            using var wrong = await client.GetAsync(baseUrl + path);
            Assert.Equal(HttpStatusCode.MethodNotAllowed, wrong.StatusCode);
        }
        using var json = new StringContent("{}");
        using var listWrong = await client.PostAsync(baseUrl + "list", json);
        Assert.Equal(HttpStatusCode.MethodNotAllowed, listWrong.StatusCode);
    }
}
