# BOXP-1285　無停止の論理退避と隔離復元

## 今回の差分

手動試験用のライブラリと合成試験だけを追加する。クラスタへの登録、実行入口、秘密や通信の設定は含めない。既存のRSA予行とは形式が異なる。

1. 取得役が langfuse の events/ を全ページ列挙する。監査の走査上限に合わせて200件・本文合計32 MiB、属性一覧1 MiBまでとし、条件付きGETと再一覧を照合する。差異があれば破棄する。同一ETag・同一時刻の更新や一覧間の一時的な変更を排除するスナップショット保証はない。
2. 管理側で直列化した入力を専用の新規ローカルresticに1回だけ保存する。照合用の長さとSHA-256は信頼した呼出側で保持する。リポジトリとその親は関係者以外が変更できない使い捨て領域とし、復号検査中は他の処理から書き込まない。読み戻し側の1世代と全パックを検査し、dump結果を照合する。
3. 隔離先の空バケットを確認してから条件付きPUTし、再列挙と再読出しで全件の内容・属性を比較する。失敗時は中止し、呼出側で作業領域ごと回収する。

## 合成試験

Node 26、restic 0.20.0。RESTIC_TEST_BINARY に検証済み実行ファイルの絶対パス、RESTIC_TEST_TMPDIR に専用の空の作業領域を指定する。どちらかが未指定なら実物を使う試験はスキップされる。コアダンプを無効にし、外部通信を遮断した環境で以下を実行する。

```sh
node --test --test-concurrency=1 tests/chainsaw/langfuse/{events,restic,roundtrip,envelope}.test.mjs
```

## 本番実施までに別途必要な確認

- 取得と隔離のアダプタを分離し、取得役のSTS・通信相手・期限を限定する。監査の成功、対象と容量、既知障害からの悪化の有無を開始直前に再確認する。
- 鍵は既存管理namespace内だけで使用する。非共有の既存Driveに専用の暗号文だけを1世代、無償50 GiB以内で保存し、実際の読戻しから検査する。既存巻やhomeは経由しない。
- 重複起動、処理中断、同期や再作成でも再取得しない仕組み、メモリ限定の作業場所と上限、隔離先からの通信遮断、期限内の撤去を合成データで予行する。外部試験送信はしない。
- 通常審査・CI後、反映と撤去でStorageClass再作成や既存巻変更が起きないことを確認する。実退避は一度限りで異常時は再試行しない。
- 隔離MinIOで全件照合、再起動後の走査継続と60分以上の観測、期限対象だけの消失を確認する。成否を問わず一時権限・経路を撤去し、取得から48時間以内に作業分の廃棄を確認する。本番の修復・切替は対象外。

## 固定版との結合予行

Linux amd64 の新しいネットワーク名前空間で lo だけを有効化し、外向き経路がないことを確認する。コアダンプを禁止し、HOME、TMPDIR、RESTIC_TEST_TMPDIR を実行専用ディレクトリにする。そこに @aws-sdk/client-s3 3.1192.0 を配置し、上記の restic と MINIO_TEST_BINARY を絶対パスで指定する。後者は argoproj/langfuse/minio.yaml の index 3614fc2e、linux/amd64 manifest f7ef2e5d、layer 8132deb0 の usr/bin/minio。各段の digest を確認し、試験内でもバイナリの SHA-256 を検査する。未指定なら結合試験をスキップする。

```sh
node --test --test-concurrency=1 tests/chainsaw/langfuse/{events,restic,roundtrip,envelope,minio}.test.mjs
```

一覧はミリ秒、GET の HTTP 日時は秒までのため、GET のみ一覧の秒未満切捨ても許す。前後一覧はミリ秒で比較する。GET で判明する未対応の表示・キャッシュ・期限・転送先属性やタグ数が正の場合は中止する。応答に現れない属性は検出できない。

試験用資格だけで 127 件を 50 件ずつ列挙し、対象外 1 件を除く。取得元を停止・廃棄し、独立保存した暗号文を別ディレクトリにコピーして送信側を消す。復号後は別の空の MinIO に復元する。同名の条件付き PUT が 412 で拒否され、再起動前後に内容・属性が一致し、再起動後も events/ のみの 1 日設定が残ることを確認する。合成データのローカル保存を使う。実際の STS 制約、監査イメージ内の SDK 版、実時間の期限処理や内部走査、クラスタの隔離は別途確認する。

## 取得開始の単回制御

取得用の入口は captureOnce とする。取得を許す版は、監査・隔離確認後の専用 ConfigMap langfuse/langfuse-events-boxp-1285 の UID と resourceVersion の組を外から一度だけ固定する。起動ごとの GET で取り直さない。固定した全起動で同一の組を使い、同名再作成や同期で再発行しない。専用対象を条件付き JSON Patch で使用済みにして immutable にする。更新応答を失ったら取得せず、後続の GET で成功扱いにしない。更新前の拒否でも当該処理は中止。未消費のまま別の起動が先に進める場合があるので、異常時の全起動停止や運用上の再実行禁止は別途必要。

本差分は通信を注入するライブラリまで。通信側には認証済み Kubernetes API への単発 PATCH とその直接応答が必要。dry-run、リダイレクト、再試行、応答の再利用は禁止。名前限定 patch だけの一時権限、UID と版の固定手順、Pod の再作成防止、撤去手順を反映前に検証する。langfuse/networkpolicy.yaml は同一 namespace への通信を許すため、取得役や隔離先に許可規則を追加するだけで宛先を絞れるとはみなさない。管理側の既存 relay は codex-workspace 専用のため使い回さない。

### 再現手順

Lean 4.36.0、Node 26、TLC (7c00e6c)、Java 21。RUN は使い捨ての絶対パス、TLA_JAR は tla2tools.jar の絶対パス。

```sh
model="$PWD/tests/chainsaw/langfuse/once"
lean --run "$model/Once.lean" > "$RUN/traces" &&
  ONCE_TRACES="$RUN/traces" node --test tests/chainsaw/langfuse/{once,events,envelope}.test.mjs
(cd "$RUN" && java -XX:+UseParallelGC -cp "$TLA_JAR" tlc2.TLC -workers 1 "$model/Once.tla")
```

Lean は直列の全操作列で開始最大1回、消費後0回を証明。TLC は2起動が更新・応答受信の間に中断したり、同名再作成が起きる場合に、取得開始数と受信待ち成功応答数の和が1以下となることを検査。原子的な更新、巻戻しなし、固定版の再発行なしを仮定し、取得完了は保証しない。模擬 API の直列比較は5操作、深さ0〜4の781列に限る。ONCE_TRACES 未指定なら比較をスキップ。応答保留の重複試験を含め、実際の並行実行・認可・ネットワークや仕様自体の妥当性は証明しない。

## API と通信制限の予行

captureOnce には起動ごとに createPatch を1個渡す。クラスタ CA、専用の短命トークン、Service IP 10.96.0.1 を引数とし、kubernetes.default.svc を検証する。固定パスへの PATCH は1回、既定10秒、応答最大64 KiB。テストでは loopback 専用のポートを使用する。接続先や証明書が変わった場合は中止する。Role は指定名の patch に限るが、RBAC だけでは更新内容までは制限できない。

Linux の user・network・PID namespace、Python 3、Node 26、OpenSSL、curl、jq が必要。controller-tools の envtest-v1.37.0-linux-amd64.tar.gz を配布一覧の SHA-512 と照合して展開。TMPDIR は専用の絶対パス、ENVTEST_BIN は展開した controller-tools/envtest の絶対パス。合成試験の利用者・証明書・etcd は終了時に廃棄する。

```sh
node --test tests/chainsaw/langfuse/{api,routes}.test.mjs
timeout 60 bash tests/chainsaw/langfuse/api-race.sh
```

実 kube-apiserver の隔離起動で別名 PATCH と同名 GET は403、並行2件と旧版再送で一覧開始は計1件。合成一覧で直ちに失敗させる。実 Pod の投影トークン・ admission・経路は対象外。

langfuse-routes.mjs は自動反映しない Calico 設定案。既存の順序指定なしの同一 namespace 許可より前に、各方向を明示的な Deny で閉じる。取得役は本番 MinIO、API、管理役だけに送信。管理役は専用搬送役と隔離復元役だけに送信。復元役は同じ Pod の MinIO と loopback で通信し外向き通信は禁止。DNS 許可なし。API は Service と変換後の3宛先を実施前にも照合する。

外部搬送役の制限と認証、役割間の相互認証、ラベルの一意性、上位ポリシーとホスト経路、実際の疎通・拒否は未検証。専用搬送役を未制限で起動しない。既存 relay は利用者固定であり新規の独立保存には使用しない。実データを扱う前に合成入力で閉域の受渡しと撤去を検証する。

## 管理側との閉域予行

上記の合成試験のうち roundtrip は OpenSSL と loopback を使い、実物を使う試験は restic 2件と roundtrip 3件。新しいネットワーク名前空間で lo だけを有効化し、前述の環境変数を指定する。

```sh
node --test --test-concurrency=1 tests/chainsaw/langfuse/{bundle,channel,restic,roundtrip}.test.mjs
```

- 取得、管理、搬送、隔離復元の4役に別々の合成証明書を発行。TLS 1.3、専用CA、SAN localhost、相手の証明書SHA-256を両端で確認する。接続ごとに長さ4バイト（big endian）と本体を1往復。再送なし。待受はloopback専用。タイムアウトは接続を閉じるだけで開始済み処理の取り消しや重複防止は保証しない。
- 管理側は排他的な一時親ディレクトリに新規resticを作り、書込終了後に専用形式へまとめる。先頭ASCII BOXP1285、続いてパス長1バイト、ファイル長4バイト（big endian）、ASCII相対パス、ファイル内容を反復。64 MiB・1024ファイル以下。config、keys 1個、snapshots 1個、index、dataのみ。config以外はファイル名と内容のSHA-256も照合。入力は信頼したsaveResticの生成物に限定し、並行変更を許さない。形式検査だけでは任意入力の暗号化を保証できない。
- 搬送側の合成保存は非空要求で新規作成、空要求で読戻し。書込と復元の成功応答は1バイトの0x01。管理側は書込後に送信元を消し、読戻した全体のSHA-256を送信前の値と比較してから別の空領域に展開。restic検査と復号後の照合を経て隔離先に渡す。確認応答欠落・破損時は打切り。合成搬送先を含む作業領域を回収する。
- 同一プロセス内の予行であり実際のPod隔離、秘密の分離、異常終了後の回収を保証しない。restic標準の鍵ファイルには暗号化された鍵に加え作成者やホスト等の平文メタデータがある。外部保存前にその扱いと暗号文限定条件の適合を確認する。Driveへの書込や認証、実証明書の配布は含まない。

## 外装暗号化と仲介処理の閉域試験

上記の鍵ファイルの平文属性も含め、管理側でリポジトリ全体を暗号化してから搬送する。合成単行パスワードの末尾のLFまたはCRLFを除き、scrypt（N=65536、r=8、p=1）で32バイトを導出。ASCII LFSEAL01、乱数salt 32バイト、乱数nonce 12バイトを順に連結したヘッダをAADとする。続いてAES-256-GCM暗号文と16バイトの認証タグ。全体で64 MiB以下。読戻し時はタグ検査、元の束のSHA-256照合、展開の順。実鍵の使用なし。

リポジトリ直下から前述のlo限定環境で実行する。bbも必要。

```sh
bb tests/chainsaw/langfuse/drive-test.bb
node --test --test-concurrency=1 tests/chainsaw/langfuse/{routes,seal,roundtrip}.test.mjs
```

- langfuse-drive.clj は既存broker.cljを読み込んだ試験プロセス内でだけ使用。Google呼出しを模擬し、実際の新規アップロード、区間送信、区間取得ハンドラを検査する。親指定なしの固定名で1回の呼出しにつき新規作成1件。完了応答のIDのみを使い、既存の汎用応答にないsharedを個別に要求する。非共有・未削除・ID・名前・サイズ・SHA-256が確認できた場合のみ読戻し関数を返す。途中の応答欠落や区間不一致では再送しない。最終応答の喪失時は外部に残ったか不明となり、再作成しない。
- Nodeから合成暗号文262163バイトを標準入力で送り、2区間の読戻し後に復号照合。127件の相互TLS試験は別のローカル搬送先。先頭識別子は暗号化の証明にならず、管理役の出力だけを受ける認証と実行回数制限は別途必要。
- 搬送役のCalico案は管理役から8444、出口はdrive-brokerの仮の専用8446のみ。既存8080/8081に通さない。受信口は未設置。brokerの汎用利用者追加、認証情報の複製、実配備なし。既存のHTTPクライアント内部のリダイレクト・再試行や割当量の欠落時挙動、保存前の非共有確認、通信相手の認証、重複起動、実際の分離・回収はこの試験では確認できない。
