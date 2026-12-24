// AgreeWatch の試験（BOXP-1409 TD-04）。期待値は vault の okaeri-room-upload-spec.md「同意の登録が失敗した時の記録」の表と例から決めた。
// SDK 3.10.7 の本物の VRC.Core.Logger に、VRCApi.cs と同じ順番・同じ文で書き込む（サーバーと Unity は無し）。
using System; using System.Linq; using System.Net; using System.Net.Http; using VRC.Core; using VRC.SDKBase.Editor.Api;
namespace VRC.SDKBase.Editor.Api { public class RequestFailedException : Exception { public HttpStatusCode StatusCode; public RequestFailedException(string m, HttpStatusCode s) : base(m) { StatusCode = s; } } public class JsonSerializationException : Exception { public JsonSerializationException(string m) : base(m) { } } }
static class T
{
    const string C = API.LOG_CATEGORY, Id = "wrld_00000000-0000-4000-8000-000000000001", Secret = "owner@example.com authcookie_abc usr_1234"; static bool failed;
    static void Body() { Logger.Log("Request body - json: {\"agreementCode\":\"content.copyright.owned\",\"agreementFulltext\":\"By clicking OK\",\"contentId\":\"" + Id + "\",\"version\":1} " + Secret, C); }
    static void Status(int n) { Logger.Log("Request finished - result: " + new HttpResponseMessage((HttpStatusCode)n), C); }
    static void Api(int n, string msg) { Body(); Status(n); Logger.LogError("Got API Error: " + msg, C); if (n == 401) Logger.LogError("Unauthorized, try logging out and in again"); Logger.LogError(msg); }
    static void Reply(string json) { Body(); Status(200); Logger.Log("Request finished - result: " + json, C); }
    static string Json(string id, int v, string code) { return "{\"agreementCode\":\"" + code + "\",\"contentId\":\"" + id + "\",\"version\":" + v + ",\"userId\":\"usr_1234\"}"; }
    static void Ok(string name, bool ok, string got) { Console.WriteLine((ok ? "ok   " : "FAIL ") + name + (ok ? "" : " → " + got)); failed |= !ok; }
    static void Case(string name, Action sdk, string want)
    {
        var w = AgreeWatch.Start(); sdk(); var got = w.Stop();
        var bare = System.Text.RegularExpressions.Regex.Replace(got, "、[0-9]+秒$", "");
        Ok(name, bare == "同意の登録: " + want, got); Ok(name + ": 秘密・ID を出さない", !new[] { "@", "cookie", "usr_", "wrld_", "http" }.Any(got.Contains), got);
    }
    static int Main()
    {
        Case("時間切れ", () => { Body(); Logger.LogError("Request timeout", C); Logger.LogException(new System.Threading.Tasks.TaskCanceledException("A task was canceled.")); }, "時間切れ");
        Case("つながらない", () => { Body(); Logger.LogError("Failed to send request", C); Logger.LogError(Secret, C); Logger.LogException(new HttpRequestException(Secret, new WebException(Secret, WebExceptionStatus.NameResolutionFailure))); }, "つながらない（NameResolutionFailure）");
        Case("つながらない（まとめた例外）", () => { Body(); Logger.LogError("Failed to send request", C); Logger.LogException(new AggregateException(new HttpRequestException("x", new System.Net.Sockets.SocketException(10054)))); }, "つながらない（ConnectionReset）");
        Case("401", () => Api(401, "\"Missing Credentials\" " + Secret), "ログインが無効（401）");
        Case("403 と2段階認証（仕様の例）", () => Api(403, "Requires Two-Factor Authentication " + Secret), "許可されない（403）、2段階認証");
        Case("403 と権限", () => Api(403, "You don't have permission"), "許可されない（403）、権限");
        Case("404", () => Api(404, "nope"), "対象が見つからない（404）");
        Case("422", () => Api(422, "nope"), "内容の審査で断られた（422）");
        Case("429", () => Api(429, "slow down"), "回数の制限（429）");
        Case("503 は本文が無い形", () => { Body(); Status(503); Logger.LogException(new RequestFailedException("Failed for https://x " + Secret, HttpStatusCode.ServiceUnavailable)); }, "VRChat 側の不調（503）");
        Case("400", () => Api(400, "bad"), "要求が受け付けられない（400）");
        Case("返事が読めない", () => { Reply("<html> " + Secret); Logger.LogException(new JsonSerializationException(Secret)); }, "返事が読めない");
        Case("空の返事", () => { Reply(""); Logger.LogException(new NullReferenceException()); }, "返事が読めない");
        Case("返事の ID と版が違う", () => Reply(Json("wrld_x", 2, "content.copyright.owned")), "返事が合わない（contentId、version）");
        Case("返事の種類が違う", () => Reply(Json(Id, 1, "other")), "返事が合わない（agreementCode）");
        Case("要求が出ていない", () => { }, "登録の要求が出ていない");
        Case("前の確認の失敗は数えない", () => { Status(500); Logger.LogError("Request timeout", C); Api(403, "x"); }, "許可されない（403）");
        Case("前の確認だけの失敗", () => { Logger.LogError("Request timeout", C); }, "登録の要求が出ていない");
        Case("知らない例外", () => { Body(); Logger.LogException(new InvalidOperationException(Secret)); }, "分類できない（InvalidOperationException）");
        foreach (var on in new[] { false, true })
        {
            if (on) Logger.EnableCategory(C); else Logger.DisableCategory(C);
            var w = AgreeWatch.Start(); w.Stop(); var twice = w.Stop();
            Ok("元に戻す（分類の設定 " + on + "）", Logger.CategoryIsEnabled(C) == on && typeof(Logger).GetField("_assignedLoggerReceiver", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Static).GetValue(null) == null, twice);
        }
        { var w = AgreeWatch.Start(); Body(); System.Threading.Thread.Sleep(2100); Logger.LogError("Request timeout", C); var got = w.Stop(); Ok("秒数を足す", got == "同意の登録: 時間切れ、2秒", got); }
        Console.WriteLine(failed ? "FAILED" : "all ok"); return failed ? 1 : 0;
    }
}
