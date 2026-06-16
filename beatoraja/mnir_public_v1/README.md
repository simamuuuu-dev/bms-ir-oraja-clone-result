# mnir_public_v1

LR2orajaの1プレイから、LR2oraja本体の通常IR送信とは別に、beatoraja/oraja互換のcloneリザルトを生成する公開1.0候補です。

この候補では、実機本体へjavaagentを入れません。メモリ解析、OS入力監視、隠しリプレイスロット、判定/ゲージ設定GUI、LR2/IIDX cloneは含めません。

開発者レビュー向けの詳細は `DEVELOPER.md`、ライセンスと対応ソースの説明は `LEGAL.md` と `NOTICE.md` を参照してください。

## 必要環境

追加でPython、pip、Node.js、外部ライブラリをインストールする必要はありません。

この配布物はPowerShellスクリプトと同梱runner jarで動作します。実行にはWindows標準のPowerShellと、beatorajaフォルダ内に同梱されている `jre\bin\java.exe` または `jdk\bin\java.exe` だけを使います。PC全体のPATHに入っているJavaやJavaFXには依存しません。

oraja clone resultの生成には、ユーザー環境の `beatoraja.jar` をclone engineとして使います。権利関係を明確にするため、配布物には `beatoraja.jar` やbeatorajaから抽出したclass群を同梱しません。`beatoraja` フォルダ直下に `beatoraja.jar` が無い場合、起動パネルで配置を求めます。

同梱runner jarの対応ソースとビルド手順は、`source/headless-runner/` に含めます。

## 対応本体

- `lr2oraja.jar`
- `EndlessDream.jar`（クローズドテスト用）

どちらも本体は通常通り起動します。追加ツールは、プレイヤーが常時保存に設定したリプレイスロットの `.brd` を読み、GUIなしのbeatoraja native engineでoraja cloneリザルトだけを作ります。

## 事前設定

LR2oraja側で、公開1.0用に使うリプレイスロットを常時保存に設定してください。

既定のテスト環境ではスロット4を使います。公開1.0で本体改造やメモリ解析を避けるため、既存の通常リプレイ機能をユーザーが明示的に使う前提にします。

## 起動

推奨:

```bat
mnir_public_v1\open_public_v1_launcher.bat
```

起動パネルで、普段使っているLR2oraja起動batと読み取るリプレイスロットを選択してRunを押してください。元のbatは変更せず、一時batを `temp/` に作成してそこから起動します。

起動パネルは `config_sys.json` と現在の `config_player.json` から、スロット1-4のリプレイ自動保存設定を読み取り、選択スロットが常時保存かどうかを表示します。ここで表示するスロット番号はbeatoraja/LR2orajaのGUI上のスロット1-4です。

起動パネルはclone再計算に使う同梱Javaのバージョンも表示します。Java 21未満の場合はRunできません。公式配布版beatorajaに含まれるJava 21以上のJREを使用してください。

起動対象batから本体jar候補を抽出し、SHA256が許可リストと一致した場合だけ起動します。jar名では認証しません。選択したbatに `-javaagent` が含まれている場合は起動を拒否します。現候補では `public_v1_allowed_clients.json` を使いますが、IR管理者側の許可hashリスト/APIと擦り合わせた後は、そちらを参照する前提です。

同時に、oraja clone engineとして使う `beatoraja.jar` の存在とSHA256も確認します。許可されていない `beatoraja.jar` ではclone resultを生成しません。

clone再計算用のrunner jarはJava 21で動くclass versionに固定しています。runner jarが同梱Javaより新しいclass versionで作られている場合は、分かりやすいエラーを出して処理を止めます。

固定batを使う場合:

通常LR2oraja:

```bat
mnir_public_v1\run_lr2oraja_public_v1.bat
```

LR2oraja-EndlessDream:

```bat
mnir_public_v1\run_lr2oraja_endlessdream_public_v1.bat
```

固定起動batはslot4 watcherを別プロセスで開始してから本体を起動します。本体起動にはjavaagentを使いません。

既に保存済みのslot4を手動処理する場合:

```bat
mnir_public_v1\process_latest_slot4.bat
```

EndlessDream扱いで手動処理する場合:

```bat
mnir_public_v1\process_latest_slot4_endlessdream.bat
```

## 出力

- `requests/`: 選択スロットのreplayから作った再計算request
- `replays/`: `.brd` から展開したReplayData JSON
- `results/`: worker実行結果
- `payloads/`: IR送信用oraja clone payload
- `queue/`: IR送信待ちqueue
- `records/`: clone player record
- `summaries/`: 人間確認用の最小txt

配布時に一般ユーザーへ見せるclone resultは、詳細JSONではなく `summaries/clone_summary_*.txt` の最小表示を想定します。内容はプレイ日時、曲名、EASY/NORMAL/HARD/EXHARDゲージ、EXSCORE、各ジャッジ数です。

IR送信成功後は、配布版では該当payload/queue/recordを削除する方針です。現候補ではIR endpoint/authが未接続なので、`queue/` に `pending_ir_send` として残します。

## 汚染防止

clone payloadは必ず次のフラグを持ちます。

```json
{
  "actual_play_result": false,
  "clone_player_result": true,
  "generated_by_clone_player": true,
  "contamination_guard": "must_not_overwrite_actual_play_scores"
}
```

LR2oraja実プレイのactual resultはLR2oraja本体の通常IR経路に任せます。このツールはactual resultを出力しません。

## 本体検証

リザルト生成時に、起動対象として認証した本体jarのSHA256をpayload/recordへ添付します。

```json
{
  "source_player_jar": "lr2oraja.jar",
  "source_player_jar_sha256": "...",
  "source_player_jar_hash_authority": "...",
  "source_player_jar_hash_verified": true
}
```

IR側は `source_player_jar_sha256` と `source_player_jar_hash_verified` を検証し、許可外の本体から生成されたclone resultを拒否できます。公開運用ではIR側が管理するhashリストを正とし、ローカルmanifestは起動前の事故防止用キャッシュとして扱う想定です。

clone engine側も同様に、次の情報をpayload/recordへ添付します。

```json
{
  "clone_engine_jar": "beatoraja.jar",
  "clone_engine_jar_sha256": "...",
  "clone_engine_jar_hash_authority": "...",
  "clone_engine_jar_hash_verified": true
}
```

## 検証状態

開発環境では、LR2oraja実機プレイ由来の89件について、beatoraja cloneとbeatoraja.jar強制再計算referenceの全項目一致を確認済みです。

公開1.0として出す前に、agentなしslot4経路で数曲のE2E確認を行います。
