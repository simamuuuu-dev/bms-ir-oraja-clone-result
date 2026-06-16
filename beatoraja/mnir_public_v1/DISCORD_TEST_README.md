# mnir_public_v1 closed test

LR2oraja または LR2oraja-EndlessDream の通常プレイから、LR2oraja本体の通常IR送信とは別に、oraja clone result を生成できるか確認するための閉鎖テスト手順です。

このテスト版は javaagent、メモリ解析、OS入力監視を使いません。ユーザーが指定した通常リプレイスロットの `.brd` を読み、GUIなしのbeatoraja native engineで再計算します。

配布物には `beatoraja.jar` を同梱していません。oraja clone resultの生成には、テスター側の `beatoraja` フォルダ直下にある `beatoraja.jar` を使います。起動パネルに `beatoraja.jar 要確認` と出る場合は、`beatoraja.jar` を配置してください。

コードの動作や安全性レビュー用の説明は `DEVELOPER.md` にあります。

## 対応本体

- LR2oraja Build 11611350155
- LR2oraja-EndlessDream 0.4.0 Windows

起動対象jarはファイル名ではなくSHA256で確認します。許可外のjarでは起動前に止まる想定です。

## 事前設定

1. LR2oraja/EndlessDream側のリプレイスロットを1つ選び、常時保存に設定します。
2. テストではまずスロット4推奨です。
3. EndlessDreamで検証する場合、Freq/rate、JudgeTrainer、Ghost Battle、Random Trainer、CONSTANT、osu関連などED独自機能はOFFにしてください。

## 起動

`beatoraja` フォルダに `mnir_public_v1` を置いた状態で、次を起動します。

```bat
mnir_public_v1\open_public_v1_launcher.bat
```

起動パネルで以下を選びます。

- 普段使うLR2oraja/EndlessDream起動bat
- 読み取るリプレイスロット番号

Runを押すと、一時batから本体とスロット監視が起動します。元のbatは書き換えません。

## 最低限のテスト

各テスターは、可能なら以下を1回ずつ試してください。

- LR2oraja通常完走
- LR2oraja HARD以上で落ちるプレイ
- LR2oraja手動中断
- EndlessDream通常完走
- EndlessDream HARD以上で落ちるプレイ
- GASあり/なしのどちらか普段使っている条件

全員が全パターンを担当する必要はありません。被ってもよいので、まずは複数環境で「起動する」「リプレイを拾う」「10秒以内にqueueまで作る」を確認します。

## 成功条件

プレイ終了後、`mnir_public_v1\summaries` に新しいtxt、`mnir_public_v1\payloads` と `mnir_public_v1\queue` に新しいJSONが作られていれば成功です。

まず `summaries\clone_summary_*.txt` を開いて、曲名、EASY/NORMAL/HARD/EXHARDゲージ、EXSCORE、各ジャッジ数が読めることを確認してください。配布時に一般ユーザーへ見せるclone resultは、この最小txtを想定します。

payload内で特に見る項目:

- `actual_play_result: false`
- `clone_player_result: true`
- `source_player`
- `source_player_jar_sha256`
- `source_player_jar_hash_verified: true`
- `clone_engine_jar_sha256`
- `clone_engine_jar_hash_verified: true`
- `result.exscore`
- `result.clear_name`
- `result.judge_counts`
- `diagnostics.replay_events_after_capture_end: 0`

`results\public_v1_oraja_clone_*.json` の `deadline_ok` が `true` なら10秒条件を満たしています。

## 報告フォーマット

Discordへ次の形で貼ってください。

```text
client: LR2oraja / EndlessDream
jar hash verified: true / false
clone engine hash verified: true / false
slot: 1 / 2 / 3 / 4
slot setting: 常時保存 / それ以外
song: 曲名
actual result: clear, EX, combo
clone result: clear, EX, BP, maxcombo
elapsed_ms:
deadline_ok: true / false
気になったこと:
```

失敗時は、以下をzipにして共有してください。

- `mnir_public_v1\logs`
- `mnir_public_v1\results`
- `mnir_public_v1\summaries`
- `mnir_public_v1\payloads`
- `mnir_public_v1\queue`
- `mnir_public_v1\state`
- `player\player名\bmsir-plugin-trace.log`
- `player\player名\bmsir-recent-uploads.txt`

ログにはプレイヤー名、IR ID、ローカルBMSパスが含まれる場合があります。必要なら共有前に伏せてください。

## 現時点の注意

このテスト版はclone resultをローカルqueueへ置くところまでです。IRへのclone result送信はまだ接続していません。

本体のactual resultはLR2oraja/EndlessDream本体の通常IR経路に任せます。このツールはactual resultを出力しません。
