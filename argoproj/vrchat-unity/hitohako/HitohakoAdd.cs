// BOXP-1530: 本人の VRChat に、非公開の新しいアバターを1体だけ足す時の「用意」「見張り」「本人の番」「結果の確かめ」。
// 仕様: Obsidian vault Projects/hitohako-3d/vrchat-upload-spec.md の12節。始めるのは HitohakoStage.cs、案内の窓は HitohakoAddGuide.cs。run.sh が一時的にプロジェクトへ置き、終わったら消す。
// - 送信を始めるのも、権利の確認で OK を押すのも本人（公式 SDK の画面）。この道具は、どちらも押さない。
// - この道具は、アバターを作る・消す・更新する呼び出しを持たない。VRChat は読むだけ。
// - 前からあるアバターの ID を、場面へ書かない。SDK は、書き出しまでの間に止まると、その時に場面に書いてある ID のアバターを VRChat から消す。だから、予約した ID から変わらないように見張る（AddGuard）。
// - 書き出すのは決めた文だけ。作者の名前・メール・認証情報は書かない。
using System; using System.Collections.Generic; using System.IO; using System.Linq; using System.Reflection; using System.Security.Cryptography; using System.Text; using System.Text.RegularExpressions; using System.Threading.Tasks;
using UnityEditor; using UnityEditor.SceneManagement; using UnityEngine; using UnityEngine.UIElements;
using VRC.Core; using VRC.SDK3A.Editor; using VRC.SDK3A.Editor.Elements; using VRC.SDK3.Avatars.Components; using VRC.SDKBase.Editor; using VRC.SDKBase.Editor.Api; using VRC.SDKBase.Editor.Elements;

public static class HitohakoAdd
{
    static AddPlan plan; static AddMarks marks; static Action<string> say; static HitohakoAddGuide guide; static string cover; // cover: 送る表紙（検査の段で撮った絵）
    static byte[] kept; static string folder; // 検査した時の、場面の中身・一式のファイル全部の控え。毎回ここへ戻してから用意する
    static AddGuard guard; static PipelineManager pipe; static AddBefore before; static Dictionary<string, string[]> rows; // いまの用意の: 見張り・場面のアバター・VRChat で読んだ前からのアバター
    static bool held, turn, open, trying, pressed, edited, armed; // 道具が動いている・本人の番・押してよい・書き出しの試しの間・本人が押した・用意した後に場面が直された・場面の「直された」印を信じてよい
    static double pressedAt, noted; static int saves; static byte[] saved, habit; static Button main; static List<object> heard; static string fault;
    static double Now { get { return EditorApplication.timeSinceStartup; } }

    // record: 検査した時の控え（起動の台本の made）。warm: シェーダーの組み立て役を起こす。dry: 書き出しだけの試し（通信なし）。off: 設定が外されたか。shot: 案内と SDK の窓の写しの置き場
    // 返す文の頭: ok（送信済み。ID 付き）・later（送らずに終えた）・要確認（成否か中身を言い切れない）・failed:（何も増えていない）
    public static async Task<string> Run(AddPlan p, string memo, string picture, string record, Func<Task> warm, Func<Task> dry, Func<bool> off, Action<string> log, string shot)
    {
        var no = Begin(p, log); if (no != null) return no; if (marks.Has("result")) return "failed: もう送ってある。もう送らない"; if (marks.Has("sending")) return "要確認 前の送信の結果が分からない。先に、読むだけの段で確かめる";
        cover = picture; if (!File.Exists(cover)) return "failed: 表紙の絵が無い。何も送っていない"; if (off()) return "later 設定が外された。何も送っていない"; kept = File.ReadAllBytes(plan.scene); folder = Prints();
        if (!File.Exists(record) || File.ReadAllText(record).Trim() != Made()) return "failed: 場面か一式のファイルが、検査した時と違う。何も送っていない"; // Unity が開いてから今まで（ログインを待つ間など）に直された物を、検査した物と取り違えない
        Say("ご本人を呼ぶ前の確かめ: " + plan.name); try { await warm(); await Look(); trying = true; try { await dry(); } finally { trying = false; } } catch (Exception e) { return marks.Has("sending") ? Cut(p, Why(e)) : "failed: 送れる形になっていない（" + Why(e) + "）。何も送っていない"; } // 印があるのは、前の送信が遅れて届いていた時（Late）
        guide = HitohakoAddGuide.Open(plan.name, memo, cover, plan.keep.Length); var how = await Turns(warm, off, shot); Show(g => g.End(how)); await Task.Delay(how.StartsWith("ok", StringComparison.Ordinal) ? 20000 : 40000); return how; // 本人が終わりを読めるように、少し待つ
    }
    // 前の送信の結果が分からない時に、読むだけ
    public static async Task<string> Read(AddPlan p, Action<string> log)
    {
        var no = Begin(p, log); if (no != null) return no; if (marks.Has("result")) return "failed: もう送ってある。もう送らない"; if (!marks.Has("sending")) return "failed: 確かめる送信が無い";
        AddResult r; try { r = await Reread(); } catch (Exception e) { return "要確認 VRChat を読み直せない（" + Why(e) + "）。印は残した"; } return Settle(r) ?? "ok 送信は成立していない。印を外した。" + r.Text;
    }
    // 思わぬ所で止まった時の文（Unity が台本を読み直した時など）。送信が済んでいれば、その結果。「送信中」の印だけがあれば、「何も増えていない」とは言わない
    public static string Cut(AddPlan p, string why)
    {
        if (AddRules.BadPlan(p) != null) return "failed: " + why; var m = new AddMarks(Path.Combine(p.state, p.planId)); if (m.Has("result")) { var r = m.Read("result").Split(new[] { '\t' }, 4); return Told(r[0] == "ok", r[3]); }
        return m.Has("sending") ? "要確認 " + why + "。送信の成否が分からない。印は残した。もう一度送らない" : "failed: " + why;
    }
    static string Told(bool good, string text) { return (good ? "ok " : "要確認 送ったが、決まりと違う所がある。もう送らない。") + text; } // 送信済みの時の文
    static string Begin(AddPlan p, Action<string> log) { Hold(true); plan = p; say = log; var bad = AddRules.BadPlan(p); if (bad != null) return "failed: " + bad; marks = new AddMarks(Path.Combine(p.state, p.planId)); return null; }

    static async Task<string> Turns(Func<Task> warm, Func<bool> off, string shot) // 用意 → 本人の番 → 読む。無いと言い切れたら、番へ戻る
    {
        for (var tries = 0; ;)
        {
            if (Quit(off)) return "later あとにする。何も送っていない"; string why; AddRules.Step step;
            try { Show(g => g.Now(HitohakoAddGuide.Phase.Prepare)); Say("用意しています: " + plan.name); await warm(); await Ready(); } catch (Exception e) { return marks.Has("sending") ? Cut(plan, Why(e)) : Quit(off) || Root() == null ? "later あとにする。何も送っていない" : "failed: 用意できない（" + Why(e) + "）。何も送っていない"; } // 用意の途中で、本人が窓を閉じた時を含む
            (step, why) = await Turn(off, shot); shot = null;
            if (step == AddRules.Step.Later || step == AddRules.Step.Retry || step == AddRules.Step.Renew) // 押されていない。印を外す
            {
                marks.Drop("sending"); if (step == AddRules.Step.Later) return "later あとにする。何も送っていない"; if (step == AddRules.Step.Renew) { tries = 0; Say("時間がたったので、用意し直します"); continue; }
                Say("用意した物が使えなくなりました: " + why + "。用意し直します"); Show(g => g.Last = why + "。用意し直しました");
            }
            else
            {
                Show(g => g.Now(HitohakoAddGuide.Phase.Reading)); AddResult r; try { r = await Reread(); } catch (Exception e) { return "要確認 VRChat を読み直せない（" + Why(e) + "）。印は残した"; }
                if (step == AddRules.Step.Stuck && r.Verdict != AddVerdict.Sent) return "要確認 書き出しか送信が、30分たっても終わらない。" + r.Text; var end = Settle(r); if (end != null) return end;
                why = guard == null ? null : guard.Stopped; Say("新しいアバターは増えていません。" + (why == null ? "" : "道具が止めた理由: " + why + "。") + "用意し直します"); Show(g => g.Last = why ?? "送らずに戻りました（権利の確認を閉じたか、書き出しに失敗しました）"); if (why == null) { tries = 0; continue; }
            }
            if (++tries >= AddRules.Tries) return "failed: 用意した物が、" + AddRules.Tries + "回続けて使えなかった（" + why + "）。何も増えていない";
        }
    }

    // ---- 用意: 場面を戻す → 見る → SDK の画面に出す → 印を付ける
    static async Task Ready()
    {
        await Look(); var known = new HashSet<string>(rows.Keys.Concat(plan.keep.Select(k => k.id)).Concat(marks.Gone())); guard = new AddGuard(known, () => pipe == null ? "" : pipe.blueprintId, v => { if (pipe != null) pipe.blueprintId = v; }, () => pressed || Shown() && !Live(), Note, Say);
        await Expose(); marks.Write("before.list", string.Join("\n", rows.Values.Select(r => string.Join("\t", r)))); marks.Write("before.json", JsonUtility.ToJson(before)); marks.Put("sending", DateTime.UtcNow.ToString("o")); // この後は、押されたかもしれない物として扱う
    }
    static void Note(string id) { if (!marks.Has("id")) marks.Put("id", id); else marks.Write("ids", (marks.Has("ids") ? marks.Read("ids") + "\n" : "") + id); } // 新しい ID の控え。2つ目からは、場面へ割り込んだ物（どちらが予約した物かは、VRChat を読んで決める）
    static async Task Look() // 場面を検査した時の中身に戻して開き、送ってよいかを確かめる。1つでも違えば止まる。VRChat は読むだけ
    {
        turn = open = pressed = edited = armed = false; saves = 0; noted = -1; saved = null; guard = null; pipe = null; before = null;
        var sdk = Sdk(); if (sdk != null && (sdk.BuildState == SdkBuildState.Building || sdk.UploadState == SdkUploadState.Uploading)) throw new Exception("SDK の画面が、ほかの書き出しか送信をしている");
        Restore(); AvatarBuilderSessionState.Clear(); // SDK が覚えている、前の1回の名前・説明・公開設定・印を消す
        var no = AddRules.WrongKit(plan, JsonUtility.FromJson<AddLabel>(File.ReadAllText(plan.folder + "/series.json"))); if (no != null) throw new Exception(no);
        var go = Fresh().gameObject; if (!go.GetComponentsInChildren<SkinnedMeshRenderer>(true).Any(s => s.sharedMesh != null && AssetDatabase.GetAssetPath(s.sharedMesh).StartsWith(plan.folder + "/", StringComparison.Ordinal))) throw new Exception("場面のアバターが、この一式から作られていない");
        var check = AppDomain.CurrentDomain.GetAssemblies().Select(a => a.GetType(plan.checker)).FirstOrDefault(t => t != null)?.GetMethod("Check", BindingFlags.Static | BindingFlags.Public, null, new[] { typeof(GameObject) }, null); if (check == null) throw new Exception("この版の検査の台本が見つからない");
        var bad = (int)check.Invoke(null, new object[] { go }); if (bad != 0) throw new Exception("この版の検査に不合格が " + bad + "件ある"); pipe = Fresh(); // 検査が場面に触っていても、送る物に残さない
        if (Changed() != null) throw new Exception("検査の後に、場面か、一式のファイルが変わっている");
        var u = APIUser.CurrentUser; if (!APIUser.IsLoggedIn || u == null) throw new Exception("VRChat のログインが切れている"); if (!u.canPublishAvatars) throw new Exception("このアカウントはアバターを送れない");
        var gone = marks.Gone(); await Late(gone); rows = (await Again(Mine)).Where(r => !gone.Contains(r.Key)).ToDictionary(r => r.Key, r => r.Value); var keep = new List<AddRemote>(); foreach (var k in plan.keep) keep.Add(await Again(() => Remote(k.id, false)));
        no = AddRules.Before(plan, keep, rows, u.id); if (no != null) throw new Exception(no); before = new AddBefore { me = u.id, keep = keep.ToArray() };
    }
    static async Task Late(ICollection<string> gone) // 前に「無い」と決めた ID が、いまも無いか。あれば、前の送信が遅れて届いていた。印を元へ戻して止める（次は読むだけになる）
    {
        foreach (var id in gone) for (var n = 0; !AddRules.Lost(await Again(() => Remote(id, false))); n++)
        {
            if (n == AddRules.Waits.Length) { marks.Back(id); throw new Exception("前に「無い」と読んだ " + id + " が、VRChat に見つかった"); } if (n == 0) Say("前に「無い」と読んだアバターが見えます。消えかけの物かもしれないので、90秒ほど読み直します"); await Task.Delay(AddRules.Waits[n] * 1000);
        }
    }
    static PipelineManager Only()
    {
        var all = Resources.FindObjectsOfTypeAll<PipelineManager>().Where(p => p.gameObject.scene.IsValid() && !EditorUtility.IsPersistent(p)).ToArray(); if (all.Length != 1) throw new Exception("場面のアバターが1つでない（" + all.Length + "）"); return all[0];
    }
    static PipelineManager Fresh() // 場面を開き直した時の、ID がまだ無い1体
    {
        EditorSceneManager.OpenScene(plan.scene); var p = Only(); if (p.gameObject.name != Path.GetFileName(plan.folder) || !p.gameObject.activeSelf || !string.IsNullOrWhiteSpace(p.blueprintId)) throw new Exception("場面のアバターが、検査した物と違う"); return p;
    }
    static void Restore() // 場面を、検査した時の中身へ戻す。開いたまま書き換えると Unity が窓を出すので、先に空の場面に替える
    {
        if (Same(File.ReadAllBytes(plan.scene), kept)) return; EditorSceneManager.NewScene(NewSceneSetup.EmptyScene, NewSceneMode.Single); File.WriteAllBytes(plan.scene, kept); AssetDatabase.ImportAsset(plan.scene); Say("場面を、検査した時の中身へ戻しました");
    }
    static bool Same(byte[] a, byte[] b) { return a != null && b != null && a.SequenceEqual(b); }
    static bool Moved() { var f = File.ReadAllBytes(plan.scene); return !Same(f, kept) && !Same(f, saved); } // 場面のファイルが、検査した時の物でも、道具が保存した物でもない
    static string Changed() { return Prints() != folder ? "検査の後に、一式のファイルが変わっている" : Moved() ? "検査の後に、場面が直されて保存されている" : null; }
    static string Prints() // 一式のファイル全部の控え（保存していない直しも、先にファイルへ書く）。検査のたびに書き直される結果の文だけは除く
    {
        AssetDatabase.SaveAssets(); using (var h = SHA256.Create()) return string.Join("\n", Directory.GetFiles(plan.folder, "*", SearchOption.AllDirectories).Concat(new[] { plan.folder + ".meta", plan.scene + ".meta" }).Where(f => !Path.GetFileName(f).StartsWith("検査結果.txt", StringComparison.Ordinal)).OrderBy(f => f, StringComparer.Ordinal).Select(f => f + " " + BitConverter.ToString(h.ComputeHash(File.ReadAllBytes(f)))));
    }
    static string Made() // 場面と一式のファイル全部の控え。起動の台本（run.sh）の made と同じ数え方
    {
        using (var h = SHA256.Create()) { Func<byte[], string> hex = b => BitConverter.ToString(h.ComputeHash(b)).Replace("-", "").ToLowerInvariant(); return hex(Encoding.UTF8.GetBytes(string.Concat(Directory.GetFiles(plan.folder, "*", SearchOption.AllDirectories).Concat(new[] { plan.scene, plan.scene + ".meta", plan.folder + ".meta" }).OrderBy(f => f, StringComparer.Ordinal).Select(f => hex(File.ReadAllBytes(f)) + "  " + f + "\n")))); }
    }
    static async Task Expose() // 用意した場面を SDK の画面に出し、名前と表紙を入れて、落ち着くまで待つ
    {
        var w = EditorWindow.GetWindow(typeof(VRCSdkControlPanel), false, "VRChat SDK"); w.Show(); w.Focus();
        for (var n = 0; ; n++) { if (guard.Broken != null) throw new Exception(guard.Broken); if (Shown() && Live() && string.IsNullOrEmpty(Sheet().ID)) break; if (n >= 60) throw new Exception("SDK の画面が、用意した場面に替わらない"); if (Main() == null) Back(); await Task.Delay(1000); }
        await Task.Delay(3000);
        for (int n = 0, good = 0; good < 3; n++) // SDK は、読み終えた後にも中身を入れ直す事がある。3回続けて合うまで待つ
        {
            if (Root() == null) throw new Exception("SDK の窓が閉じられた"); if (Main() == null) Back(); if (Main() != null && Covered(false) != null) await Clear(); Fill();
            var no = Main() == null ? "SDK の画面に、押す所が無い" : Wrong() ?? Covered(false); good = no == null ? good + 1 : 0; if (n >= 15) throw new Exception(no ?? "SDK の画面の中身が落ち着かない"); await Task.Delay(1000);
        }
        // 用意の間に場面が直されていたら、保存して見比べ、違えば用意し直す。戻して用意し直しても同じ直り方なら、Unity か SDK がいつも付ける物なので、そのまま使う
        var s = pipe.gameObject.scene; if (s.isDirty && EditorSceneManager.SaveScene(s)) { saved = File.ReadAllBytes(plan.scene); if (!Same(saved, kept) && !Same(saved, habit)) { habit = saved; edited = true; } } armed = !s.isDirty;
    }

    static async Task Clear() { await VRCSdkControlPanel.window.DismissNotification(); var r = Root(); var bar = r == null ? null : r.Q<BuilderProgress>(); if (bar != null) bar.HideProgress(); } // 前の1回の知らせと進み具合は、Build & Publish の上に重なったまま残るので、消す

    // ---- SDK の画面（読む所と、名前・説明・表紙を入れる所だけ）
    const BindingFlags Inner = BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.DeclaredOnly;
    static VisualElement Root() { var w = VRCSdkControlPanel.window; return w == null ? null : w.rootVisualElement; }
    static IVRCSdkAvatarBuilderApi Sdk() { return VRCSdkControlPanel.TryGetBuilder<IVRCSdkAvatarBuilderApi>(out var b) ? b : null; }
    static Button Main() { var r = Root(); return r == null ? null : r.Q<Button>("main-action-button"); }
    static bool Asking() { var r = Root(); return r != null && r.Query<Modal>().ToList().Any(m => m.IsOpen); } // SDK の画面に窓が出ているか（読むだけ。押さない・閉じない）
    static bool Shown() { var r = Root(); var s = r == null ? null : r.Q<AvatarSelector>(); return s != null && pipe != null && s.SelectedAvatar == pipe.GetComponent<VRCAvatarDescriptor>(); }
    static object Inside(string name) { var b = Sdk(); for (var t = b == null ? null : b.GetType(); t != null; t = t.BaseType) { var f = t.GetField(name, Inner); if (f != null) return f.GetValue(b); } throw new Exception("SDK の画面の中身を読めない: " + name); }
    static VRCAvatar Sheet() { return (VRCAvatar)Inside("_avatarData"); }
    static bool Live() // SDK の画面が、アバターを読み終えて、押すのを待っているか
    {
        var b = Sdk(); for (var t = b == null ? null : b.GetType(); t != null; t = t.BaseType) { var ui = t.GetProperty("UiEnabled", Inner); if (ui != null) return (bool)ui.GetValue(b); } if (b == null) return false; throw new Exception("SDK の画面の様子を読めない");
    }
    static void Back() { var w = VRCSdkControlPanel.window; var tab = typeof(VRCSdkControlPanel).GetMethod("SelectTab", Inner); if (w != null && tab != null) tab.Invoke(w, new[] { Enum.Parse(tab.GetParameters()[0].ParameterType, "Builder") }); } // 本人が SDK の窓の別の画面を見ていたら、Builder の画面に戻す（用意の間だけ。本人の番の間は、案内で知らせるだけ）
    static void Fill() // 名前と表紙を入れ、説明を空にする。押された後は触らない
    {
        if (pressed || Asking() || !Shown() || !Live()) return; var root = Root(); foreach (var f in new[] { "info-foldout", "build-foldout" }) { var e = root.Q<Foldout>(f); if (e != null) e.value = true; } var save = root.Q("save-changes-block"); if (save != null) save.style.display = DisplayStyle.None;
        var a = Sheet(); if (a.Name != plan.name) Type("_nameField", plan.name); if (!string.IsNullOrEmpty(a.Description)) Type("_descriptionField", ""); if ((string)Inside("_newThumbnailImagePath") == cover) return;
        var b = Sdk(); for (var t = b.GetType(); t != null; t = t.BaseType) { var m = t.GetMethod("HandleThumbnailChanged", Inner); if (m != null) { m.Invoke(b, new object[] { null, cover }); return; } } throw new Exception("SDK の画面に表紙を入れる所が見つからない");
    }
    static void Type(string field, string text) { var f = (VRCTextField)Inside(field); if (f.value == text) f.value = text + " "; f.value = text; } // 欄の字が同じだと、SDK に伝わらない
    static string Wrong() // 送る内容が、決めた物と違う所。無ければ null
    {
        try
        {
            if (pipe == null || pipe.gameObject.scene.path != plan.scene) return "用意した場面が開いていない"; var u = APIUser.CurrentUser; if (u == null || u.id != before.me || !u.canPublishAvatars) return "VRChat のログインが、用意した時と違う";
            var s = Root().Q<AvatarSelector>(); if (s != null && !Shown()) return "SDK の画面のアバターが違う"; var a = Sheet(); if (a.Name != plan.name) return "名前が、決めた物と違う"; if (!string.IsNullOrEmpty(a.Description)) return "説明が入っている"; if (a.Tags != null && a.Tags.Count != 0) return "印（タグか、内容の警告）が付いている"; if (a.ReleaseStatus != "private") return "公開設定が private でない";
            if ((string)Inside("_newThumbnailImagePath") != cover) return "表紙が、この体の物でない"; var on = (List<BuildTarget>)Inside("_selectedBuildTargets"); if (on == null || on.Count != 1 || on[0] != BuildTarget.StandaloneWindows64) return "機種が Windows だけでない"; var m = Main(); return m != null && m.text != "Build & Publish" ? "押す所が「" + m.text + "」になっている" : null;
        }
        catch (Exception e) { return "送る内容を読めない（" + Why(e) + "）"; }
    }
    static string Covered(bool button = true) // 押す所はあるのに、押せない理由（見るだけ）。無ければ null
    {
        var m = Main(); if (m == null) return null; var root = Root(); foreach (var over in new[] { root.Q("main-action-disabled-block"), root.Q("builder-notification"), root.Q<BuilderProgress>() }) if (over != null && !over.ClassListContains("d-none")) return "Build & Publish の上に、別の物が重なっている"; return !button || m.enabledInHierarchy ? null : "Build & Publish を押せない";
    }
    static string Hidden() // 本人が押す所が、画面に出ていて押せるか（見るだけ）。だめなら、案内に出す文
    {
        var m = Main(); if (m == null) return "左の窓が、別の画面になっています。上の「Builder」を押すと戻ります"; var no = Covered(); if (no != null) return no; var r = m.worldBound; var all = Root().worldBound; return r.width >= 50 && r.height >= 10 && all.Contains(r.min) && all.Contains(r.max) ? null : "Build & Publish が画面の外にある";
    }

    // ---- 見張り。Unity の毎コマで見る（SDK の画面は、タブを替えるだけでも作り直される）
    public static void Hold(bool on) { EditorApplication.update -= Tick; held = on; turn = open = false; if (heard == null) heard = new List<object>(); if (!on) return; EditorApplication.update += Tick; Tick(); } // HitohakoStage.cs が、SDK の窓を開く前に呼ぶ（窓がもう開いていれば、その場で閉じる）。Build & Publish は、本人の番の間だけ押せる
    static void Tick()
    {
        try { Keep(); fault = null; } catch (Exception e) { try { var m = Main(); if (m != null) m.SetEnabled(false); } catch (Exception) { } if (fault != e.Message) Debug.LogException(e); fault = e.Message; } // 見張れない間は、押せなくしておく
    }
    static void Keep()
    {
        See(); var root = Root(); if (root == null) return; var b = Sdk(); if (b != null && !heard.Contains(b)) { heard.Add(b); Listen(b); }
        foreach (var n in new[] { "platform-switcher-popup", "build-type-dropdown", "save-changes-button" }) { var e = root.Q(n); if (e != null && e.enabledSelf) e.SetEnabled(false); } // 機種と送り方は替えない。Save Changes は、いまあるアバターの名前と表紙を、その場で書き換える（SDK は、アバターを替えても、入れてある表紙を忘れない）
        var m = Main(); if (m == null) return; if (!ReferenceEquals(m, main)) { main = m; m.clicked += () => Clicked(m); } var can = open && !pressed && guard != null && guard.Fresh && !edited && guide != null && !guide.Later && !Asking() && Wrong() == null; if (m.enabledSelf != can) m.SetEnabled(can);
    }
    static void See() // 場面の ID と、押されたかと、場面の直しを見る
    {
        if (guard == null) return; guard.Tick(); if (turn && !pressed && (guard.Reserved != "" || guard.Broken == null && Shown() && !Live())) Press(); // 押す所の知らせを取り逃しても、SDK の様子で分かる
        if (!turn || edited || guard.Busy || guard.Over || pipe == null) return; var s = pipe.gameObject.scene;
        if (guard.Reserved == "" || armed && noted >= 0) { if (armed && s.isDirty) edited = true; return; }
        // SDK が新しい ID を書くと、場面は「直された」扱いになる。1秒待って場面を保存し、落ち着いた所から、また見る（それまでの約2秒の直しは分からない）
        if (noted < 0) { noted = Now; armed = false; return; } if (Now < noted + 1) return; if (saves == 0 && Moved()) { edited = true; return; }
        if (saves > 0 && !s.isDirty) { armed = true; return; } if (saves == 3) Say("場面が落ち着かないので、この1回は、窓が出ている間の場面の直しを見分けられません"); if (++saves > 3) return; noted = Now; if (EditorSceneManager.SaveScene(s)) saved = File.ReadAllBytes(plan.scene);
    }
    static void Clicked(Button m) // SDK の処理が先に始まっている。送られるのは、押した時の画面の内容
    {
        if (!held) return; open = false; m.SetEnabled(false); var no = Wrong(); if (guard != null && no != null) guard.Spoil(no); if (turn) Press(); See();
    }
    static void Press() { if (pressed) return; pressed = true; open = false; pressedAt = Now; Say("本人が Build & Publish を押しました: " + plan.name); try { marks.Put("pressed", DateTime.UtcNow.ToString("o")); } catch (Exception) { guard.Spoil("「押した」の印を書けない"); } }
    static void Listen(IVRCSdkAvatarBuilderApi b) // SDK の知らせ。書き出しが終わるまでの間に例外を投げると、SDK はそこで止まり、いま予約した物を消す
    {
        b.OnSdkBuildStart += (s, go) => { if (trying) return; if (guard == null) throw new Exception("本人の番でないので、書き出しません"); guard.BuildStart(() => Refuse(go)); Show(g => g.Now(HitohakoAddGuide.Phase.Building)); };
        b.OnSdkBuildSuccess += (s, path) => { if (trying || guard == null) return; guard.Built(Began); try { marks.Write("print", Stamp(path)); } catch (Exception) { Say("書き出した物の控えを書けないので、届いた物とは比べられません"); } };
        b.OnSdkBuildFinish += (s, m) => { if (!trying && guard != null) guard.BuildFinish(); };
        b.OnSdkUploadStart += (s, e) => { if (guard == null) return; guard.UploadStart(); Say("新しいアバターを送り始めました"); Show(g => g.Now(HitohakoAddGuide.Phase.Sending)); };
        b.OnSdkBuildError += Failed; b.OnSdkUploadError += Failed; b.OnSdkUploadFinish += (s, m) => { if (guard != null) guard.Finish(); };
    }
    static void Failed(object s, string why) { if (trying || guard == null) return; guard.Failed(); Say("SDK が途中で止まりました（" + Clean(why) + "）"); }
    static string Refuse(object go) // 書き出しの直前に、もう一度見る。だめなら、その理由
    {
        if (!turn) return "本人の番でない"; if (pipe == null || !ReferenceEquals(go, pipe.gameObject)) return "用意した物と違うアバターを送ろうとしている"; if (VRC_SdkBuilder.ActiveBuildType != VRC_SdkBuilder.BuildType.Publish) return "Build & Publish でない"; See(); return edited ? "用意した後に、場面が直されている" : Wrong() ?? Changed();
    }
    static string Began() { try { marks.Write("started", DateTime.UtcNow.ToString("o")); return null; } catch (Exception) { return "「送り始めた」の印を書けない"; } } // 書き出せた時。中身を送る前の、最後に止められる所なので、書けなければここで止める（SDK が予約を消す）。印が無いのに中身が送られる事は無い
    static string Stamp(string path) { using (var h = MD5.Create()) using (var f = File.OpenRead(path)) return Convert.ToBase64String(h.ComputeHash(f)) + "\t" + f.Length; } // VRChat のファイルの記録と同じ形（md5 の base64）

    // ---- 本人の番。押されたか・終わったか・使えなくなったかを見る。1回目だけ、画面の写しを取る（担当が、押す所が見えているかを確かめてから知らせる）
    static bool Quit(Func<bool> off) { return off() || guide == null || guide.Later; }
    static async Task<(AddRules.Step, string)> Turn(Func<bool> off, string shot)
    {
        var g = guard; turn = open = true; Tick(); Show(v => v.Now(HitohakoAddGuide.Phase.Yours)); Say("本人の操作待ち: 「" + plan.name + "」の番です。VRChat SDK の窓で Build & Publish を押してください"); double start = Now, began = -1, over = -1, tick = 0, last = Now; var asked = false;
        while (true)
        {
            await Task.Delay(200); if (Now - last > 5) pressedAt += Now - last; last = Now; AddRules.Step step; string why; // 権利の確認が Unity の小さな窓で出ている間は、Unity ごと止まる。その間は、待ちに数えない
            try
            {
                var asking = Asking(); if (asking || g.Busy) pressedAt = Now; if (!g.Busy) began = -1; else if (began < 0) began = Now; if (asking && pressed && !asked) { asked = true; Say("本人の操作待ち: 「" + plan.name + "」の権利の確認です。読んで、よければ OK を押してください"); }
                why = g.Broken ?? (edited ? "用意した後に、場面が直されている" : over >= 0 && Now - over > AddRules.Stay ? Wrong() ?? Covered() : null);
                step = AddRules.Next(new AddRules.Seen { Busy = g.Busy, Pressed = pressed, Ended = g.Over, Asking = asking, Quit = Quit(off) || Root() == null, Spoiled = why != null, Idle = Now - pressedAt, Long = began < 0 ? 0 : Now - began, Open = Now - start });
                if (step == AddRules.Step.Wait)
                {
                    if (g.Busy) continue; Show(v => v.Now(asking && pressed ? HitohakoAddGuide.Phase.Asking : pressed ? HitohakoAddGuide.Phase.Pressed : HitohakoAddGuide.Phase.Yours)); if (pressed || Now < tick) continue; tick = Now + 1; Fill(); Tick();
                    var no = Wrong(); Show(v => v.Hint(no ?? Hidden())); if (Main() == null && APIUser.CurrentUser != null) over = -1; else if ((no ?? Covered()) == null) over = -1; else if (over < 0) over = Now; if (shot != null && Now > start + 4) { var to = shot; shot = null; Show(v => v.Copy(to)); } continue; // 別の画面を見ている間は、待つ
                }
            }
            catch (Exception e) { Debug.LogException(e); continue; } // 様子を読めない間は、決めない
            turn = open = false; Tick(); return (step, why);
        }
    }

    // ---- 結果の確かめ（読むだけ）。言い切れるまで、90秒ほど読み直す
    static async Task<AddResult> Reread()
    {
        if (marks.Has("started") && guard != null && guard.Over && !guard.Started) marks.Drop("started"); // 印を付けた後、中身を送る前に止まったと、同じ回の中で分かった
        var was = JsonUtility.FromJson<AddBefore>(marks.Read("before.json")); var old = File.ReadAllText(marks.At("before.list")).Split('\n').Where(l => l != "").Select(l => l.Split('\t')).ToDictionary(c => c[0]); var gone = marks.Gone();
        for (var n = 0; ; n++)
        {
            await Task.Delay(AddRules.Waits[n] * 1000); var u = APIUser.CurrentUser; if (u == null || u.id != was.me) throw new Exception("VRChat のログインが、用意した時と違う");
            var id = marks.Has("id") ? marks.Read("id") : ""; var now = id == "" ? null : await Again(() => Remote(id, true)); var also = new List<AddRemote>(); if (marks.Has("ids")) foreach (var o in marks.Read("ids").Split('\n').Distinct().Where(o => o != id)) also.Add(await Again(() => Remote(o, false))); foreach (var o in gone) also.Add(await Again(() => Remote(o, false))); var list = await Again(Mine);
            Func<IList<AddRemote>, AddResult> judge = all => AddRules.Judge(plan, was, old, gone, marks.Has("pressed"), marks.Has("started"), id, marks.Has("print") ? marks.Read("print").Split('\t')[0] : "", now, also, list, all); var r = judge(null);
            if (r.Verdict != AddVerdict.Unsure) { var keep = new List<AddRemote>(); foreach (var k in was.keep) keep.Add(await Again(() => Remote(k.id, false))); r = judge(keep); }
            if (r.Good || n + 1 == AddRules.Waits.Length) return r; if (n == 0) Say("まだ言い切れません。遅れて届く事があるので、90秒ほど読み直します");
        }
    }
    static string Settle(AddResult r) // 読んだ結果で、印と場面を決める。無いと言い切れて、番へ戻ってよい時は null
    {
        if (r.Verdict == AddVerdict.Unsure) return "要確認 " + r.Text; if (r.Verdict == AddVerdict.Absent) { marks.Clear(); return r.Good ? null : "要確認 送信は成立していないが、前からのアバターに違う所がある。" + r.Text; }
        try { Write(r.Id); marks.Put("result", (r.Good ? "ok" : "check") + "\t" + plan.planId + "\t" + r.Id + "\t" + r.Text); } catch (Exception e) { return "要確認 送信は成立しているが、場面か印に残せない（" + Why(e) + "）。もう送らない。" + r.Text; } return Told(r.Good, r.Text);
    }
    static void Write(string id) // 送った物の場面に、新しい ID を残す（組み立てた物は prefab の実体なので、記録しないと保存されない）
    {
        guard = null; pipe = null; if (kept != null) Restore(); EditorSceneManager.OpenScene(plan.scene); var p = Only(); if (p.gameObject.name != Path.GetFileName(plan.folder)) throw new Exception("場面のアバターが違う"); var s = p.gameObject.scene;
        if (p.blueprintId != id) { p.blueprintId = id; PrefabUtility.RecordPrefabInstancePropertyModifications(p); EditorUtility.SetDirty(p); EditorSceneManager.MarkSceneDirty(s); if (!EditorSceneManager.SaveScene(s)) throw new Exception("場面を保存できない"); } if (!File.ReadAllText(plan.scene).Contains(id)) throw new Exception("場面に新しい ID が入らない");
    }

    // ---- VRChat を読む
    static async Task<T> Again<T>(Func<Task<T>> f) { for (var n = 1; ; n++) try { return await f(); } catch (Exception e) when (n < 5) { Say("VRChat を読めないので、間をあけて読み直します（" + n + "回目。" + Why(e) + "）"); await Task.Delay(n * 5000); } }
    static async Task<AddRemote> Remote(string id, bool print)
    {
        VRCAvatar a; try { a = await VRCApi.GetAvatar(id, true); } catch (ApiErrorException e) when (e.StatusCode == System.Net.HttpStatusCode.NotFound) { return new AddRemote { id = id }; } var pc = (a.UnityPackages ?? new List<VRCUnityPackage>()).Where(p => p.Platform == "standalonewindows" && (string.IsNullOrEmpty(p.Variant) || p.Variant == "standard")).OrderBy(p => UnityVersion.Parse(p.UnityVersion)).ToArray(); var file = pc.Length == 0 ? "" : pc.Last().AssetUrl ?? ""; var md5 = "";
        if (print && AddRules.FileId(file) != "") try { md5 = (await VRCApi.Get<VRCFile>("file/" + AddRules.FileId(file), forceRefresh: true)).Versions?.LastOrDefault(v => v != null && v.Version.ToString() == AddRules.FileNo(file))?.File?.MD5 ?? ""; } catch (Exception) { } // 書き出した物と比べるだけ。読めなければ、そう書く
        return new AddRemote { exists = true, id = a.ID, name = a.Name ?? "", author = a.AuthorId, release = a.ReleaseStatus, pending = a.PendingUpload, version = a.Version, updated = a.UpdatedAt.ToUniversalTime().ToString("o"), file = file, print = md5, platforms = string.Join("+", (a.UnityPackages ?? new List<VRCUnityPackage>()).Select(p => p.Platform).Distinct()) };
    }
    static async Task<Dictionary<string, string[]>> Mine() // 自分のアバターの一覧の全部: ID・版・更新時刻・公開設定・名前
    {
        var found = new Dictionary<string, string[]>(); ApiCache.Clear();
        for (int page = 0, offset = 0; page < 100; page++)
        {
            var got = new TaskCompletionSource<List<ApiAvatar>>(); ApiAvatar.FetchList((o, _) => got.TrySetResult(o.ToList()), e => got.TrySetException(new Exception("自分のアバターの一覧を読めない")), ApiAvatar.Owner.Mine, ApiAvatar.ReleaseStatus.All, null, 20, offset, ApiAvatar.SortHeading.None, ApiAvatar.SortOrder.Descending, null, null, true, false, null, false);
            if (await Task.WhenAny(got.Task, Task.Delay(60000)) != got.Task) throw new Exception("自分のアバターの一覧が返らない"); var list = await got.Task; if (list.Count == 0) return found; offset += list.Count; var n = found.Count;
            foreach (var a in list) found[a.id] = new[] { a.id, a.version.ToString(), a.updated_at.ToUniversalTime().ToString("o"), a.releaseStatus ?? "", (a.name ?? "").Replace("\t", " ").Replace("\n", " ") }; if (found.Count == n) throw new Exception("一覧の続きが進まない");
        }
        throw new Exception("一覧が長すぎる");
    }

    // ---- 知らせ。どれも、送信の途中で例外を出さない
    static void Show(Action<HitohakoAddGuide> f) { try { if (guide != null) f(guide); } catch (Exception e) { Debug.LogException(e); } }
    static void Say(string s) { s = Clean(s); try { File.AppendAllText(marks.At("progress.txt"), DateTime.UtcNow.ToString("o") + " " + s + "\n"); } catch (Exception) { } try { say(s); } catch (Exception e) { Debug.LogException(e); } }
    static string Why(Exception e) { return e.GetType() == typeof(Exception) ? Clean(e.Message) : HitohakoStage.Why(e); }
    static string Clean(string s) { return Regex.Replace(s ?? "", @"[\w.+-]+@[\w.-]+|authcookie\S*|https?://\S+|usr_\S+|[A-Za-z0-9+/=_]{40,}", "<…>").Replace("\n", " "); }
}

// ==== ここから下は Unity に触らない
[Serializable] public class AddPlan { public string planId, series, set, name, folder, scene, checker, state; public int revision; public AddKeep[] keep; } // 足す1体と、変えない体（台帳のいまの物の全部）
[Serializable] public class AddKeep { public string id, name, series; }
[Serializable] public class AddLabel { public string series, set; public int revision; }
[Serializable] public class AddRemote { public bool exists, pending; public string id, name, author, release, updated, file, print, platforms; public int version; } // file: いまの PC 用の本体。print: 本体の md5（VRChat の記録。読めなければ空）
[Serializable] public class AddBefore { public string me; public AddRemote[] keep; } // 用意した時の: ログインしている人・変えない体
public enum AddVerdict { Sent, Absent, Unsure } // 送信済み・無いと言い切れる・言い切れない
public class AddResult { public AddVerdict Verdict; public bool Good; public string Id, Text; } // Good: 決まりと違う所が1つも無い（言い切れない時は、いつも false）

public class AddMarks // 送信の印。1つの計画に1つの場所
{
    readonly string dir; public AddMarks(string dir) { this.dir = dir; Directory.CreateDirectory(dir); } public string At(string n) { return Path.Combine(dir, n); }
    public bool Has(string n) { return File.Exists(At(n)); } public string Read(string n) { return File.ReadAllText(At(n)).Trim(); } public void Drop(string n) { File.Delete(At(n)); }
    public void Put(string n, string text) { if (Has(n)) throw new IOException("印がもうある: " + n); Write(n, text); }
    public void Write(string n, string text) { using (var f = new FileStream(At(n + ".tmp"), FileMode.Create)) { var b = Encoding.UTF8.GetBytes(text + "\n"); f.Write(b, 0, b.Length); f.Flush(true); } if (Has(n)) File.Delete(At(n)); File.Move(At(n + ".tmp"), At(n)); } // 書き切ってから名前を付ける（途中で落ちた物を印と数えない）
    public void Clear() { var n = 1; while (Directory.Exists(At("absent-" + n))) n++; Directory.CreateDirectory(At("absent-" + n)); foreach (var m in new[] { "pressed", "id", "ids", "print", "sending" }) if (Has(m)) File.Move(At(m), Path.Combine(At("absent-" + n), m)); } // 無いと言い切れた1回の印を、よける（「送り始めた」がある回は、ここへ来ない）。「送信中」は最後（途中で落ちても、次は読む所から）
    public void Back(string id) { var d = Directory.GetDirectories(dir, "absent-*").First(x => Ids(x).Contains(id)); Put("sending", DateTime.UtcNow.ToString("o")); foreach (var m in new[] { "pressed", "id", "ids", "print" }) if (File.Exists(Path.Combine(d, m))) File.Move(Path.Combine(d, m), At(m)); } // よけた印を、元へ戻す。「送信中」は最初（同じ理由）。前からの体の控え（before.*）は戻さず、いちばん新しい用意の物と比べる: その回の分は、「無い」と決めた時に比べ終わっている。古い控えだと、後で本人が変えた物を、送信のせいと数えてしまう
    static IEnumerable<string> Ids(string d) { return new[] { "id", "ids" }.Select(n => Path.Combine(d, n)).Where(File.Exists).SelectMany(File.ReadAllLines).Where(l => l != ""); }
    public HashSet<string> Gone() { return new HashSet<string>(Directory.GetDirectories(dir, "absent-*").SelectMany(Ids)); } // 前に「無い」と決めた ID。一覧に残っている事も、遅れて見つかる事もあるので、いつも ID で読み直す
}

public static class AddRules
{
    public enum Step { Wait, Read, Stuck, Later, Retry, Renew } // 待つ・終わったので読む・終わらない・送らずに終える・用意し直す（回数に限り）・時間がたったので用意し直す
    public const int Tries = 5; public const double Patience = 180, Limit = 1800, Stay = 20, Stale = 10800; // 用意し直す回数。押した後に何も起きない時・書き出しと送信・番なのに押せないままの時・押されない時に待つ秒
    public static readonly int[] Waits = { 3, 5, 7, 15, 15, 15, 15, 15 }; // 読み直す間隔（秒）
    public class Seen { public bool Busy, Pressed, Ended, Asking, Quit, Spoiled; public double Idle, Long, Open; } // 書き出しか送信の途中・本人が押した・SDK が終わったか道具が止めた・SDK の窓が出ている・やめる・使えなくなった。Idle: 押した後に何も起きない秒、Long: 途中のままの秒、Open: 番が来てからの秒
    public static Step Next(Seen s)
    {
        if (s.Busy) return s.Long > Limit ? Step.Stuck : Step.Wait; if (s.Pressed) return s.Ended || !s.Asking && s.Idle > Patience ? Step.Read : Step.Wait; // 押した後は、読むまで何も決めない
        return s.Quit ? Step.Later : s.Asking ? Step.Wait : s.Spoiled ? Step.Retry : s.Open > Stale ? Step.Renew : Step.Wait;
    }
    public static bool Good(string id) { return Regex.IsMatch(id ?? "", "^avtr_[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$"); }
    public static string BadPlan(AddPlan p)
    {
        if (p == null || !Regex.IsMatch(p.planId ?? "", "^[a-z0-9][a-z0-9-]{0,63}$")) return "計画の番号が読めない"; if (string.IsNullOrEmpty(p.series) || string.IsNullOrEmpty(p.set) || p.revision <= 0 || string.IsNullOrWhiteSpace(p.name)) return "計画に足りない項目がある";
        var f = Regex.Match(p.folder ?? "", "^Assets/([A-Za-z0-9_-]+)$").Groups[1].Value; if (f == "" || p.scene != "Assets/Scenes/" + f + ".unity" || p.checker != f + ".HitohakoChecker" || !(p.state ?? "").StartsWith("/", StringComparison.Ordinal)) return "計画の置き場所が違う";
        if (p.keep == null || p.keep.Length == 0 || p.keep.Any(k => k == null || !Good(k.id) || string.IsNullOrWhiteSpace(k.name) || string.IsNullOrEmpty(k.series))) return "計画の、変えないアバターを読めない"; if (p.keep.Select(k => k.id).Distinct().Count() != p.keep.Length) return "計画の、変えないアバターが重なっている";
        return p.keep.Any(k => k.name == p.name || k.series == p.series) ? "足すアバターと、変えないアバターが同じ物を指している" : null;
    }
    public static string WrongKit(AddPlan p, AddLabel l) { return l == null || l.series != p.series || l.set != p.set || l.revision != p.revision ? "一式の札が、計画と違う" : null; }
    static string Part(string url, int n) { var m = Regex.Match(url ?? "", @"/(file_[0-9a-f-]{36})/([0-9]+)(/|$)"); return m.Success ? m.Groups[n].Value : ""; } public static string FileId(string url) { return Part(url, 1); } public static string FileNo(string url) { return Part(url, 2); }
    public static bool Lost(AddRemote r) { return r == null || !r.exists || r.release == "hidden"; } // VRChat で消した物は、番号だけが残る事がある
    static bool Hidden(string[] row) { return row[3] == "hidden"; }
    public static string Before(AddPlan p, IList<AddRemote> keep, IDictionary<string, string[]> list, string me) // 番を出してよいか。だめなら、その理由
    {
        for (var i = 0; i < p.keep.Length; i++)
        {
            var r = keep[i]; Func<string, string> no = s => "いまあるアバター「" + p.keep[i].name + "」" + s; if (Lost(r)) return no("が VRChat に無い"); if (string.IsNullOrEmpty(me) || r.author != me) return no("の作者が、ログインしている人と違う");
            if (r.release != "private") return no("が非公開でない"); if (r.pending) return no("が予約だけの状態"); if (r.name != p.keep[i].name) return no("の名前が、台帳と違う"); if (FileId(r.file) == "") return no("のファイルを読めない"); if (!list.ContainsKey(r.id)) return no("が、自分の一覧に無い");
        }
        return list.Values.Any(r => r[4] == p.name && !Hidden(r)) ? "「" + p.name + "」という名前のアバターが、もうある" : null;
    }
    // 読んだ値だけで決める（仕様12節の「読んだ結果」の表と「遅れて届く物」）。started: 「送り始めた」の印がある（Unity を開き直した後の回でも分かる）。also: 新しい ID の控えのほかに、場面へ割り込んだ ID と、前に「無い」と決めた ID。keep が null の時は、変えない体をまだ読んでいない
    public static AddResult Judge(AddPlan p, AddBefore was, IDictionary<string, string[]> old, ICollection<string> gone, bool pressed, bool started, string id, string print, AddRemote now, IList<AddRemote> also, IDictionary<string, string[]> list, IList<AddRemote> keep)
    {
        var extra = list.Values.Where(r => !Hidden(r) && r[0] != id && !old.ContainsKey(r[0]) && !gone.Contains(r[0])).ToArray(); Func<string, AddResult> unsure = s => new AddResult { Verdict = AddVerdict.Unsure, Id = id, Text = s + "。印は残した。もう一度送らない" }; // gone は、一覧ではなく、ID で読み直した物（also）で見る
        var other = also.FirstOrDefault(o => !Lost(o)); if (other != null && (id == "" || Lost(now))) return unsure("新しい ID の控えのほかに、" + other.id + " が VRChat にある" + (other.pending ? "（予約だけ）" : ""));
        if (started && Lost(now)) return unsure("中身を送り始めたはずなのに、" + id + " が VRChat に見えない（遅れているのかもしれない）"); // 送り始めた後は、SDK は予約を消さない。だから、どの回でも「無い」とは決めない
        if (id == "" && pressed) return unsure("本人が押した後、新しい ID を受け取れていない。空の予約が残ったかもしれない（中身は送られていない）" + (extra.Length == 0 ? "" : "。控えに無いアバターが " + extra.Length + "体ある"));
        if (id == "" || Lost(now)) { if (extra.Length != 0) return unsure("新しいアバターは無いが、控えに無いアバターが " + extra.Length + "体ある"); } else if (now.pending) return unsure(id + " の予約だけが残っている（中身は届いていない）"); else if (now.author != was.me) return unsure(id + " の作者が、ログインしている人と違う");
        // ここまで来れば、送信済みか、無いかの、どちらか。前からのアバターが同じかを見る
        var bad = new List<string>(); var moved = 0; foreach (var o in old.Values.Where(o => !Hidden(o))) if (!list.TryGetValue(o[0], out var r) || r[3] != o[3] || r[4] != o[4]) bad.Add("前からのアバター「" + o[4] + "」が、消えたか、名前か公開設定が変わった"); else if (r[1] != o[1] || r[2] != o[2]) moved++;
        for (var i = 0; keep != null && i < was.keep.Length; i++) { var k = was.keep[i]; var r = keep[i]; if (Lost(r) || r.pending || r.author != k.author || r.release != k.release || r.name != k.name) bad.Add("いまあるアバター「" + k.name + "」が変わった"); else if (r.file != k.file) bad.Add("いまあるアバター「" + k.name + "」の中身が、送る間に替わった"); }
        var rest = "前からのアバター " + old.Values.Count(o => !Hidden(o)) + "体は" + (bad.Count == 0 ? "同じ" : "確かめが要る") + (moved == 0 ? "" : "（版か時刻だけの動き " + moved + "体）"); if (id == "" || Lost(now)) return new AddResult { Verdict = AddVerdict.Absent, Good = keep != null && bad.Count == 0, Id = id, Text = rest + (bad.Count == 0 ? "" : "。" + string.Join("、", bad)) };
        if (other != null) bad.Add("ほかに、" + other.id + " が VRChat にある" + (other.pending ? "（予約だけ）" : "")); if (now.release != "private") bad.Add("private でない"); if (now.name != p.name) bad.Add("名前が違う"); if (!list.ContainsKey(id)) bad.Add("自分の一覧に無い"); if (extra.Length != 0) bad.Add("控えに無いアバターが " + extra.Length + "体ある"); if (FileId(now.file) == "") bad.Add("届いたファイルを読めない");
        var known = !string.IsNullOrEmpty(print) && !string.IsNullOrEmpty(now.print); if (known && print != now.print) bad.Add("書き出した物と違う中身が届いている");
        return new AddResult { Verdict = AddVerdict.Sent, Good = keep != null && bad.Count == 0, Id = id, Text = id + " 作者=本人 公開設定=" + now.release + " 版=" + now.version + " 名前=" + (now.name == p.name ? "同じ" : "違う") + " 対応=" + now.platforms + "。" + rest + "。" + (known ? print == now.print ? "中身は書き出した物と同じ" : "中身が違う" : "中身の md5 は比べられなかった") + (bad.Count == 0 ? "" : "。違う所: " + string.Join("、", bad)) };
    }
}

// 用意してから終わるまでの、場面に書いてある ID の見張り。止める時は例外を投げる（SDK の知らせの中で投げると、そこで終わる）
public class AddGuard
{
    readonly ICollection<string> known; readonly Func<string> read; readonly Action<string> write, note, say; readonly Func<bool> asked; bool built;
    // known: 前からあるアバターの ID。asked: 本人が押したか（押す前に入った ID は、予約した物ではない）。note: 新しい ID を控える
    public AddGuard(ICollection<string> known, Func<string> read, Action<string> write, Func<bool> asked, Action<string> note, Action<string> say) { this.known = known; this.read = read; this.write = write; this.asked = asked; this.note = note; this.say = say; Reserved = ""; }
    public string Reserved { get; private set; } // SDK が予約した、新しい ID
    public string Broken { get; private set; } // この用意が使えなくなった理由
    public string Stopped { get; private set; } // この見張りが、書き出しか送信の前に止めた理由。その時は、SDK から終わりの知らせが来ない
    public bool Busy { get; private set; } // 書き出しか送信の途中
    public bool Started { get; private set; } // SDK が中身を送り始めた
    public bool Over { get; private set; } // 終わったか、止めた
    public bool Fresh { get { return Reserved == "" && Broken == null && !Busy && !Over; } }
    public void Spoil(string why) { if (Broken != null) return; Broken = why; say("この用意は使えません: " + why); }
    public void Tick()
    {
        var id = read() ?? ""; if (id == Reserved) return; if (Over) { if (id != "") write(Reserved); return; } // 終わった後に SDK が空にするのは、そのまま
        if (Reserved != "") // 予約した物へ戻す。SDK が消すのは、いま予約した物だけになる。入ったのが知らない ID なら、そちらが予約した物かもしれないので、控えておく
        {
            write(Reserved); if (AddRules.Good(id) && !known.Contains(id)) try { note(id); } catch (Exception) { } Spoil("場面の ID が、予約した物から変わった"); return;
        }
        if (!AddRules.Good(id) || known.Contains(id) || !asked()) { write(""); Spoil("場面に、予約した物でない ID が入った"); return; } Reserved = id; try { note(id); } catch (Exception) { Spoil("新しい ID の控えを書けない"); }
    }
    void Check(Func<string> wrong)
    {
        Tick(); string why; try { why = Over ? "この番は、もう終わっている" : Broken ?? (Reserved == "" ? "新しい ID が予約されていない" : wrong == null ? null : wrong()); } catch (Exception e) { why = "送る前の確かめができない（" + e.GetType().Name + "）"; }
        Tick(); why = why ?? Broken; if (why == null) return; if (!Over) Stopped = why; Over = true; Busy = false; say("止めました: " + why); throw new Exception(why);
    }
    public void BuildStart(Func<string> wrong) { if (Busy) { Tick(); throw new Exception("前の書き出しか送信が、まだ終わっていない"); } Check(wrong); Busy = true; built = false; } // wrong: 送る内容が、決めた物と違う所
    public void Built(Func<string> wrong) { Check(wrong); built = true; } // wrong: 送る前に残す印を、書けない時の理由
    public void BuildFinish() { if (built) Check(null); else Finish(); } // SDK は、書き出しが終わった時と、送信が終わった時に「終わり」と言う。書き出せた後の1つ目は、まだ途中
    public void UploadStart() { Tick(); Busy = Started = true; } // ここからは止めない。止めると、空の予約が残る
    public void Failed() { Tick(); built = false; }
    public void Finish() { Tick(); Over = true; Busy = false; }
}
