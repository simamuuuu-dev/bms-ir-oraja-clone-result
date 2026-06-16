# 開発者向け説明

この文書は、`mnir_public_v1` のAI生成コードが何をしているか、公開前レビューでどこを確認すべきかを説明するものです。

結論から言うと、この候補版は **LR2oraja / LR2oraja-EndlessDream の1プレイから、通常リプレイスロットに保存された `.brd` を読み、beatoraja/oraja基準のclone resultをローカル生成する** ツールです。

本体プロセスへの `javaagent` 注入、メモリ解析、OS入力監視、隠しリプレイスロット、実機リザルトの偽装送信は行いません。

## スコープ

公開1.0の目的:

- LR2oraja / LR2oraja-EndlessDream のactual resultは本体の通常IR経路に任せる
- 本ツールは `actual_play_result: false` のoraja clone resultだけを生成する
- clone resultはIR側でactual resultと別名前空間として扱う
- 配布物には `beatoraja.jar` を同梱しない

公開1.0でやらないこと:

- LR2 / IIDX clone resultの生成
- raw input監視
- メモリ解析
- 本体改造
- beatoraja.jarやbeatoraja class群の再配布
- IRへの直接送信

## ディレクトリ構成

```text
mnir_public_v1/
  open_public_v1_launcher.bat
  public_v1_allowed_clients.json
  scripts/
    open_public_v1_launcher_gui.ps1
    run_public_v1_session.ps1
  workers/
    watch_replay_slot4.ps1
    run_public_v1_oraja_clone_worker.ps1
  runners/
    oraja-headless-fast-preflight.jar
  requests/
  replays/
  results/
  payloads/
  queue/
  records/
  summaries/
  logs/
  state/
  temp/
```

空ディレクトリは実行時出力用です。公開配布では過去の `logs`, `payloads`, `queue`, `records`, `requests`, `replays`, `results`, `summaries`, `state`, `temp` の中身を含めない方針です。

## 実行フロー

1. ユーザーが `open_public_v1_launcher.bat` を起動する
2. GUIがユーザー指定のLR2oraja/EndlessDream起動batを読む
3. bat内のjar候補を抽出し、SHA256を `public_v1_allowed_clients.json` と照合する
4. batに `-javaagent` が含まれる場合は起動を拒否する
5. `beatoraja.jar` がbeatorajaフォルダ直下に存在するか確認する
6. `beatoraja.jar` のSHA256を `clone_engines` と照合する
7. GUIが一時batを `temp/` に生成する
8. 一時batが watcher を起動し、元batを変更せずに本体を起動する
9. watcherが指定リプレイスロットの `.brd` 更新を待つ
10. 更新された `.brd` をworkerへ渡す
11. workerがbeatorajaフォルダ同梱の `jre\bin\java.exe` または `jdk\bin\java.exe` を選ぶ
12. runner jarのclass versionが同梱Javaで実行可能か確認する
13. workerがrunner jarと `beatoraja.jar` をclasspathに入れてheadless再計算する
14. `payloads/`, `queue/`, `records/`, `results/` に内部用clone resultを保存する
15. `summaries/` に人間確認用の最小txtを保存する

## 主要コンポーネント

### `open_public_v1_launcher_gui.ps1`

GUIと起動前検証を担当します。

主な処理:

- LR2oraja/EndlessDream起動batの選択
- リプレイスロット1-4の選択
- `config_sys.json` と `config_player.json` からリプレイ自動保存設定を表示
- clone再計算に使うbeatorajaフォルダ同梱Javaのバージョンを表示し、Java 21未満ならRun不可にする
- 起動対象jarのSHA256認証
- clone engine用 `beatoraja.jar` の存在確認とSHA256認証
- 一時bat生成

このGUIは元の起動batを書き換えません。

### `run_public_v1_session.ps1`

一時batから呼ばれるセッション制御です。

主な処理:

- watcherを別プロセスで起動
- ユーザー指定の元batをそのまま起動
- 本体終了時にwatcherを停止

### `watch_replay_slot4.ps1`

指定リプレイスロットを監視します。ファイル名は歴史的に `slot4` を含みますが、実際には `-Slot 1..4` を受け取ります。

主な処理:

- source player jarのSHA256再検証
- `player/player名/replay` の対象スロット `.brd` を監視
- ファイルサイズと更新時刻が安定してからworkerを呼ぶ

### `run_public_v1_oraja_clone_worker.ps1`

実際のclone result生成と出力を担当します。

主な処理:

- `beatoraja.jar` のSHA256認証
- beatorajaフォルダ同梱Javaのみを使用し、PATH上のJavaは使わない
- runner jarのclass versionと同梱Java versionを検証する
- `runners/oraja-headless-fast-preflight.jar` と `beatoraja.jar` をclasspathに設定
- `.brd` からrequest JSONを生成
- beatoraja native engineをGUIなしで駆動
- payload / queue / record / aggregateを書き出す

## runner jarについて

`runners/oraja-headless-fast-preflight.jar` は、beatoraja内部APIを使ってreplayをheadless再生する小さなJava runnerです。

重要な点:

- `beatoraja.jar` を同梱せず、ユーザー環境の `beatoraja.jar` をclasspathで参照する
- 音声/動画/GUIを生成しない
- `ReplayData` とBMS/song DB情報から再計算する
- beatorajaの判定・ゲージ処理を実際に呼ぶ

このrunnerはbeatorajaの内部クラスに依存しており、一部でreflection / `Unsafe` を使います。これは本体プロセスのメモリを読むためではなく、GUIなしで必要なbeatorajaオブジェクトを構築するためです。

この公開候補では、runner jarの対応ソースコードとビルド手順を `source/headless-runner/` に含めます。バイナリだけの配布にはしません。

配布するrunner jarはJava 21向け、class file major version 65でビルドします。これにより、beatoraja 0.8.8系の同梱JRE 21でそのまま実行できます。workerはPC全体のJavaを探さず、beatorajaフォルダ内の同梱Javaだけを使います。

## 入力データ

本ツールが読む主な入力:

- ユーザーが選択した通常リプレイスロットの `.brd`
- `config_sys.json`
- `config_player.json`
- `songdata.db`
- 対象BMSファイル
- `lr2oraja.jar` または `EndlessDream.jar` のSHA256
- `beatoraja.jar` のSHA256

読まないもの:

- OSのキーボード入力
- raw input
- 他プロセスのメモリ
- 本体プロセス内部状態
- 隠しリプレイスロット

## 出力データ

主な出力:

- `requests/native_recalc_request_*.json`
- `replays/replay_slot*.json`
- `results/worker_result_*.json`
- `payloads/ir_payload_*.json`
- `queue/ir_queue_*.json`
- `records/clone_player_record_*.json`
- `summaries/clone_summary_*.txt`

IR送信はまだ未接続です。現候補では `queue` に `pending_ir_send` として残します。一般ユーザー向けの確認表示は、詳細JSONではなく `summaries/clone_summary_*.txt` を使う想定です。

## 汚染防止

clone resultには必ず以下のフラグを入れます。

```json
{
  "actual_play_result": false,
  "clone_player_result": true,
  "generated_by_clone_player": true,
  "contamination_guard": "must_not_overwrite_actual_play_scores"
}
```

IR側はこの結果をactual scoreとして扱ってはいけません。

source player側のhash:

```json
{
  "source_player": "lr2oraja-endlessdream",
  "source_player_jar": "EndlessDream.jar",
  "source_player_jar_sha256": "...",
  "source_player_jar_hash_verified": true
}
```

clone engine側のhash:

```json
{
  "clone_engine_jar": "beatoraja.jar",
  "clone_engine_jar_sha256": "...",
  "clone_engine_jar_hash_verified": true
}
```

IR側では、少なくとも `actual_play_result == false`, `clone_player_result == true`, `source_player_jar_hash_verified == true`, `clone_engine_jar_hash_verified == true` を確認してから受理する想定です。

## なぜbeatoraja.jarを同梱しないか

beatorajaはGPLv3です。GPLv3のもとで再配布自体は可能ですが、バイナリを同梱する場合はライセンス表示、対応ソース提供、改変表示などの義務が発生します。

このプロジェクトでは権利関係の火種を減らすため、公開配布物に `beatoraja.jar` やbeatorajaから抽出したclass群を入れません。ユーザーが自分の環境に置いている `beatoraja.jar` をclone engineとして参照し、そのSHA256を記録します。

開発者レビュー観点では、これは「beatorajaを再配布するツール」ではなく「ユーザー環境のbeatorajaをheadless clone engineとして呼び出すツール」です。

## ライセンス上の注意

runner jarはbeatoraja内部APIに依存します。公開リポジトリではrunnerのソースコードを含め、GPLv3互換のライセンスを採用するのが安全です。

避けるべき配布:

- `beatoraja.jar` の同梱
- beatorajaのclassだけを抽出したjarの同梱
- runner jarだけを公開してソースを出さない配布
- 「beatoraja開発者公認」と誤解される表記

推奨する配布:

- 本ツールのソースコードを公開
- runner jarのソースとビルド手順を公開
- `beatoraja.jar` は同梱しない
- 対応するsource player / clone engine hashを明示
- clone resultはactual resultではないと明記

## EndlessDreamでの制限

EndlessDreamは通常プレイではLR2oraja仕様に近いですが、ED独自機能が絡む場合は公開1.0では非対応扱いにします。

公開1.0でOFF推奨:

- Freq/rate
- JudgeTrainer
- Ghost Battle
- Random Trainer
- CONSTANT
- osu関連

理由は、これらが譜面タイミング、判定ランク、配置、IR保存条件に影響し得るためです。

## レビュー時に見るべき点

開発者が確認すべきコード上のポイント:

- `open_public_v1_launcher_gui.ps1`
  - 元batを書き換えていないか
  - `-javaagent` を追加していないか
  - `-javaagent` を含む元batを拒否しているか
  - jar認証がSHA256ベースか
  - `beatoraja.jar` 不在時にRunできないか
  - 同梱JavaがJava 21未満のときRunできないか

- `watch_replay_slot4.ps1`
  - 通常リプレイスロットだけを見ているか
  - ファイル安定待ちがあるか
  - source player hashを再検証しているか

- `run_public_v1_oraja_clone_worker.ps1`
  - `beatoraja.jar` hashを再検証しているか
  - PATH上のJavaではなく、beatorajaフォルダ同梱Javaだけを使っているか
  - runner jarのclass versionを事前検査しているか
  - 出力payloadにactual/clone分離フラグが入るか
  - clone engine hashがpayload/recordに残るか
  - IR直接送信をしていないか

- `oraja-headless-fast-preflight.jar` のソース
  - 他プロセスメモリを読んでいないか
  - OS入力監視をしていないか
  - GUI/音声/動画ロードを避けているか
  - beatorajaの判定・ゲージ処理を実際に呼んでいるか

## 既知のリスク

- beatoraja内部APIに依存するため、対象 `beatoraja.jar` のhashが変わると壊れる可能性がある
- `beatoraja.jar` の許可hashリストはIR管理者側と同期する必要がある
- ED独自機能が有効なプレイは公開1.0では検証対象外
- runner jarはbeatoraja内部APIに依存するため、対象hash変更時に再検証が必要
- IR送信成功後のローカル削除処理はまだ未接続

## 現時点の検証結果

ローカル開発環境では以下を確認済みです。

- LR2oraja起動batのSHA256認証
- EndlessDream起動batのSHA256認証
- `beatoraja.jar` clone engineのSHA256認証
- スロット4常時保存からの `.brd` 検出
- 10秒以内のoraja clone result生成
- payload / queue / recordへのclone result出力
- summariesへの人間向け最小txt出力
- `actual_play_result: false` の付与
- source player hash / clone engine hashのpayload出力
- runner jarの対応ソースとビルド手順の同梱
- GNU GPL v3ライセンス本文の同梱

開発者レビュー後に追加で行うべきこと:

- IR管理者側のhashリスト/API連携
- IR送信成功後のpayload/queue/record削除
- 複数環境での閉鎖テスト
