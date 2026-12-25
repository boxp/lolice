// AgreeWatch の試験（BOXP-1409 TD-04・TD-05）。期待値は vault の okaeri-room-upload-spec.md「同意の登録が失敗した時の記録」の表と例から決めた。
// 要求の処理（VRCApi）と同意の登録（VRCCopyrightAgreement.Agree）は SDK 3.10.7 の本物のコード。代役は通信（Net.Reply）と Unity の画面だけ。
using System; using System.Collections.Concurrent; using System.Collections.Generic; using System.Linq; using System.Net; using System.Net.Http; using System.Text; using System.Threading; using System.Threading.Tasks;
using VRC.Core; using VRC.SDKBase; using VRC.SDKBase.Editor.Api;
public class Net : HttpMessageHandler
{
    public static Func<HttpRequestMessage, Task<HttpResponseMessage>> Reply;
    protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage r, CancellationToken c) { return Reply(r); }
}
public class Loop : SynchronizationContext // Unity と同じく、続きを1本のスレッドで流す
{
    readonly BlockingCollection<Action> q = new BlockingCollection<Action>();
    public override void Post(SendOrPostCallback d, object s) { q.Add(() => d(s)); }
    public static void Run(Func<Task> f) { var l = new Loop(); SetSynchronizationContext(l); var t = f(); t.ContinueWith(_ => l.q.CompleteAdding()); foreach (var a in l.q.GetConsumingEnumerable()) a(); t.GetAwaiter().GetResult(); }
}
public struct Other { public string AgreementCode { get; set; } }
static class T
{
    const string C = API.LOG_CATEGORY, Id = "wrld_00000000-0000-4000-8000-000000000001", Me = "usr_00000000-0000-4000-8000-0000000000aa", Name = "Taro Yamada"; static bool failed;
    static HttpResponseMessage Res(int n, string body, string type = "application/json") { var r = new HttpResponseMessage((HttpStatusCode)n) { Content = new StringContent(body, Encoding.UTF8, type) }; r.Headers.Add("Set-Cookie", "auth=authcookie_abc"); return r; }
    static string Err(string msg) { return "{\"error\":{\"message\":" + Newtonsoft.Json.JsonConvert.ToString(msg) + ",\"status_code\":400},\"secretField\":\"leak\"}"; }
    static string Good(string id, int v, string code) { return "{\"agreementCode\":\"" + code + "\",\"contentId\":\"" + id + "\",\"version\":" + v + ",\"userId\":\"" + Me + "\"}"; }
    static void Ok(string name, bool ok, string got) { Console.WriteLine((ok ? "ok   " : "FAIL ") + name + (ok ? "" : " → " + got)); failed |= !ok; }
    static void Check(string name, string got, string want)
    {
        Ok(name, System.Text.RegularExpressions.Regex.Replace(got, "、[0-9]+秒$", "") == "同意の登録: " + want, got);
        Ok(name + ": 秘密・ID・ほかの項目を出さない", !new[] { "@", "cookie", "usr_", "wrld_", "http", "Taro", "leak", "By clicking", "\n" }.Any(got.Contains), got);
    }
    // 同意の登録1回。before=前の確認、during=登録の返事を待つ間に走る別の要求
    static string One(Func<HttpResponseMessage> reply, Func<HttpResponseMessage> other = null, bool agree = true, int wait = 0)
    {
        string got = null; Task<bool> a = null;
        Loop.Run(async () =>
        {
            var w = AgreeWatch.Start(Me, Name, ""); var gate = new TaskCompletionSource<bool>();
            Net.Reply = async r =>
            {
                if (r.Method == HttpMethod.Post && r.RequestUri.AbsolutePath.EndsWith("/agreement")) { if (other != null) await gate.Task; if (wait > 0) await Task.Delay(wait); return reply(); }
                await Task.Yield(); return (other ?? (() => Res(200, "{\"agreed\":false}")))();
            };
            await VRCCopyrightAgreement.HasAgreement(Id);
            if (agree)
            {
                a = VRCCopyrightAgreement.Agree(Id);
                if (other != null)
                {
                    foreach (var f in new Func<Task>[] { () => VRCApi.Get<Other>("worlds/x"), () => VRCApi.Post<Other, Other>("other", new Other { AgreementCode = "x" }), () => VRCCopyrightAgreement.HasAgreement(Id) }) try { await f(); } catch (Exception e) { VRC.Core.Logger.LogError(e.Message); VRC.Core.Logger.LogException(e); }
                    gate.SetResult(true);
                }
                await a;
            }
            got = w.Stop();
        });
        return got;
    }
    static void Case(string name, Func<HttpResponseMessage> reply, string want)
    {
        Check(name, One(reply), want);
        Check(name + "（別の要求が 403・503・時間切れ・成功で挟まる）", One(reply, () => Res(403, Err("OTHER two-factor"))), want);
        foreach (var o in new Func<HttpResponseMessage>[] { () => Res(503, "OTHER", "text/plain"), () => { throw new TaskCanceledException(); }, () => Res(200, Good("wrld_z", 9, "z")) }) { var got = One(reply, o); Ok(name + "（ほかの別の要求）", got.StartsWith("同意の登録: " + want) && !got.Contains("OTHER"), got); }
    }
    static int Main()
    {
        const string Code = "content.copyright.owned";
        Case("時間切れ", () => { throw new TaskCanceledException(); }, "時間切れ");
        Case("つながらない", () => { throw new HttpRequestException(Me, new WebException(Me, WebExceptionStatus.NameResolutionFailure)); }, "つながらない（NameResolutionFailure）");
        Case("403 と理由の文（仕様の例）", () => Res(403, Err("Requires Two-Factor Authentication")), "許可されない（403）、理由の文「Requires Two-Factor Authentication」");
        Case("400 と ID・メール（仕様の例）", () => Res(400, Err("World wrld_1234abcd-0000-4000-8000-000000000001 not found for boxp@example.com")), "要求が受け付けられない（400）、理由の文「World <…> not found for <…>」");
        Case("401", () => Res(401, Err("\"Missing Credentials\"")), "ログインが無効（401）、理由の文「\"Missing Credentials\"」");
        Case("404", () => Res(404, Err("nope")), "対象が見つからない（404）、理由の文「nope」");
        Case("422", () => Res(422, Err("rejected")), "内容の審査で断られた（422）、理由の文「rejected」");
        Case("429", () => Res(429, Err("slow down")), "回数の制限（429）、理由の文「slow down」");
        Case("503 は本文が無い形", () => Res(503, ""), "VRChat 側の不調（503）、理由の文なし（空）");
        Case("message が無い JSON", () => Res(400, "{\"secretField\":\"leak\"}"), "要求が受け付けられない（400）、理由の文なし（JSON）");
        Case("error が文だけの JSON", () => Res(400, "{\"error\":\"Bad agreement for " + Me + "\",\"secretField\":\"leak\"}"), "要求が受け付けられない（400）、理由の文「Bad agreement for <…>」");
        Case("HTML は題だけ", () => Res(400, "<html><head><title>400 Bad Request</title></head><body>leak " + Me + "</body></html>", "text/html"), "要求が受け付けられない（400）、理由の文「400 Bad Request」");
        Case("題の無い HTML", () => Res(400, "<html>leak</html>", "text/html"), "要求が受け付けられない（400）、理由の文なし（HTML）");
        Case("ほかの本文", () => Res(400, "leak " + Me, "text/plain"), "要求が受け付けられない（400）、理由の文なし（ほか）");
        Case("返事が読めない", () => Res(200, "<html> " + Me), "返事が読めない");
        Case("返事の ID と版が違う", () => Res(200, Good("wrld_x", 2, Code)), "返事が合わない（contentId、version）");
        Case("返事の種類が違う", () => Res(200, Good(Id, 1, "other")), "返事が合わない（agreementCode）");
        Check("要求が出ていない", One(null, null, false), "登録の要求が出ていない");
        Check("前の確認だけの失敗", One(null, () => Res(500, Err("x")), false), "登録の要求が出ていない");
        foreach (var p in new[] {
            new[] { "本人の名前", "User TARO yamada can't upload", "User <…> can't upload" },
            new[] { "URL と認証の値", "see https://vrchat.com/home?token=abc auth=xyz authcookie_deadbeef Bearer abcdef", "see <…> <…> <…> <…>" },
            new[] { "住所と長い数字", "from 192.168.10.20 at 1234567890 v3", "from <…> at <…> <…>" },
            new[] { "英字でない語", "山田さん 400 contentId is invalid", "<…> 400 contentId is invalid" },
            new[] { "長い語", new string('a', 25) + " ok", "<…> ok" },
            new[] { "改行は1行に", "a\nb\r\n\tc", "a b c" },
            new[] { "空の文", "", null } })
            Check("伏せ方: " + p[0], One(() => Res(400, Err(p[1]))), "要求が受け付けられない（400）、理由の文" + (p[2] == null ? "なし（空）" : "「" + p[2] + "」"));
        { var got = One(() => Res(400, Err(string.Concat(Enumerable.Repeat("word ", 100))))); var s = got.Substring(got.IndexOf('「') + 1); s = s.Substring(0, s.IndexOf('」')); Ok("160字まで", s.Length <= 161 && s.Length > 150, got); }
        { var got = One(() => { throw new TaskCanceledException(); }, null, true, 2100); Ok("秒数を足す", got == "同意の登録: 時間切れ、2秒", got); }
        var field = typeof(VRC.Core.Logger).GetField("_assignedLoggerReceiver", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Static);
        foreach (var on in new[] { false, true }) foreach (var had in new ILoggerReceiver[] { null, new Mine() })
        {
            if (on) VRC.Core.Logger.EnableCategory(C); else VRC.Core.Logger.DisableCategory(C); VRC.Core.Logger.AssignLoggerProvider(had);
            var w = AgreeWatch.Start(); w.Stop(); var twice = w.Stop();
            Ok("元に戻す（分類の設定 " + on + "、前の受け口 " + (had != null) + "）", VRC.Core.Logger.CategoryIsEnabled(C) == on && field.GetValue(null) == (object)had, twice);
        }
        Console.WriteLine(failed ? "FAILED" : "all ok"); return failed ? 1 : 0;
    }
}
class Mine : ILoggerReceiver
{
    public void Log(string m, string c, UnityEngine.Object o) { } public void LogWarning(string m, string c, UnityEngine.Object o) { } public void LogError(string m, string c, UnityEngine.Object o) { } public void LogException(Exception e, string c) { }
    public void LogFormat(string c, UnityEngine.Object o, string f, params object[] a) { } public void LogWarningFormat(string c, UnityEngine.Object o, string f, params object[] a) { } public void LogErrorFormat(string c, UnityEngine.Object o, string f, params object[] a) { }
}
