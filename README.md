# MuseDroid

自分の Android 端末を [Muse](https://gadgets.muse.ai/) の Gadget として使える、非公式の Android アプリです。別のスマートフォンから Muse に話しかけて、Android の画面を操作したり、端末の状態を確認したりできます。ペアリング後は PC をつないでおく必要はありません。

**Android 10 以上** · arm64-v8a / x86_64 · Kotlin + Python · [利用ガイド](docs/guide.md) · [Apache-2.0](LICENSE)

## Muse に頼めること

| 頼み方の例 | Android での動作 |
| --- | --- |
| 「電卓を開いて、10 × 20 ＋ 30 を計算して」 | 画面からボタンを探し、一括で最大12回タップ。操作した順番を表示します。 |
| 「いま開いている画面の項目を教えて」 | ユーザー補助で取得できるテキストやボタンを読み取ります。 |
| 「充電はあとどれくらい？」 | 電池残量や充電状態を取得します。 |
| 「買い物リストをメモして」 | アプリ内の共有メモに保存します。 |
| 「この端末に『おかえり』と表示して」 | ホームにメッセージカードを表示します。 |

操作時には、Muse と同期したアバター付きのカーソルが動きます。タップは波紋、文字入力は光る枠、スクロールは矢印で示します。**端末操作 → 操作エフェクト → プレビュー** で、ほかのアプリに触れずに試せます。

> [!IMPORTANT]
> ユーザー補助を有効にすると、初期モードでは接続中の Muse が前面アプリの表示内容を読み取り、ボタン操作や文字入力を行えます。ほかのアプリに切り替えた後も有効です。パスワード欄などは除外しますが、すべての機密情報を識別できるわけではありません。機密情報を扱う前に「端末操作」でオフにしてください。

## ビルドして試す

このリポジトリはソースコード配布です。JDK 17、Android SDK Platform 35、Build Tools 35.0.0、Platform Tools、Python 3.13 を用意します。Windows の PowerShell では次の手順で標準版を作れます。

```powershell
git clone https://github.com/yamichi77/muse-droid.git
cd muse-droid
$env:MUSE_BUILD_PYTHON = py -3.13 -c "import sys; print(sys.executable)"
.\scripts\build.ps1 -Checks
```

生成先は `out/MuseDroid.apk`、アプリ ID は `io.github.yamichi77.musedroid` です。ビルドした PC のローカル開発鍵で署名されるため、更新には同じ鍵が必要です。

USB デバッグを許可したテスト端末を接続し、一覧からインストール先を選びます。

```powershell
.\scripts\install.ps1
.\scripts\install.ps1 -Serial '対象のシリアル' -Launch
```

ホームで **端末内で試す → 表示テスト** を押すと、SDK トークンなしでカードの表示を確認できます。終了するには「すべて停止」を押します。

## Muse と接続する

1. Bluetooth LE の周辺機器モードに対応した Android と、Muse アプリを入れた別のスマートフォンを用意します。両方をインターネットに接続します。
2. [SDK 利用条件](https://gadgets.muse.ai/sdk-terms)を確認し、[自分の SDK トークン](https://gadgets.muse.ai/settings/sdk-tokens)を発行します。MuseDroid の「ペアリングを始める」から入力し、「登録を開始」を押します。
3. Muse 側でコミュニティデバイスを許可し、デバイスの追加画面から対象の Android を選びます。MuseDroid で「接続してホームへ」を押し、「接続済み」を確認します。
4. 画面操作を使う場合は「端末操作」から Android のユーザー補助設定を開き、「MuseDroid・画面操作」を有効にします。内容の確認だけなら「読むだけ」に切り替えます。

写真と概略位置の自動送信は、初期状態ではどちらもオフです。オンにすると、ロック解除中はほかのアプリの使用中でも、Muse の依頼に応じて個別の確認なしでメインチャットへ送信します。「共有・設定」から個別に解除できます。

[利用ガイド](docs/guide.md)に、ペアリングのトラブル対処、権限と停止方法、全コマンド、任意の PC 接続、テスト手順をまとめています。

## 開発時の漏えい対策

貢献する場合は [Betterleaks](https://github.com/betterleaks/betterleaks) と Python 3.10 以上を用意し、クローンごとに次の設定を行ってください。検証には Betterleaks 1.10.1 を使用しました。

```sh
betterleaks version
git config --local core.hooksPath .githooks
git hook run pre-commit
```

- **コミット前**にステージした差分を、**push 前**に送信対象の履歴とコミット情報を検査します。検出時やツールが実行できない場合は処理を止めます。
- [検出ルール](.betterleaks.toml)には標準ルールのほか、Muse SDK トークン、メールアドレス、国内携帯番号、ユーザーディレクトリ、端末シリアルの記載例などを含めています。
- 画像、個人用 APK、署名鍵、ペアリング情報、ログはコミットしないでください。過去のコミットに秘密情報が残っている場合、最新版で削除しても push は止まります。漏えいしたトークンは失効・再発行してください。

ローカルフックは GitHub 上の直接編集には適用されません。氏名や住所など自由記述の個人情報は、投稿前に人の目でも確認してください。

## ライセンス

MuseDroid は Meta の公式製品ではありません。[Muse Gadget SDK](https://github.com/facebookincubator/muse-gadget-sdk) を同梱し、[Muse Gadget Everywhere](https://github.com/hypery11/muse-gadget-everywhere) の一部を移植しています。各プロジェクトの出典と変更点は [NOTICE](NOTICE)、コードのライセンスは [LICENSE](LICENSE) を参照してください。SDK トークンには別途利用条件があります。
