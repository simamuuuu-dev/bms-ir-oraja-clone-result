# MNIR public-v1

LR2oraja / LR2oraja-EndlessDream の通常プレイから、通常リプレイスロットに保存された `.brd` を読み、beatoraja/oraja基準の clone result を生成する公開1.0候補です。

このリポジトリは、BMS-IR側で actual result と clone result を明確に分離して扱うための検証用実装です。実機本体の actual result は LR2oraja / EndlessDream 本体の通常IR経路に任せ、このツールは `actual_play_result: false` の oraja clone result だけを生成します。

## 含まれるもの

- `beatoraja/mnir_public_v1/`: リリースzipで `mnir_public_v1/` として展開される公開1.0候補
- `beatoraja/mnir_public_v1/source/headless-runner/src/`: runner jar の対応ソース
- `beatoraja/mnir_public_v1/source/headless-runner/build_headless_runner.ps1`: runner jar のビルド手順
- `LICENSE`: GNU GPL v3
- `NOTICE.md`: upstream / 配布方針 / 権利関係の説明

## 含まれないもの

- `beatoraja.jar`
- `lr2oraja.jar`
- `EndlessDream.jar`
- beatoraja / LR2oraja / EndlessDream から抽出したclass群
- javaagent
- メモリ解析コード
- OS入力監視コード
- 過去の検証ログ、payload、replay展開JSON

oraja clone engine には、ユーザー自身が用意した `beatoraja.jar` を使います。配布物に本体jarを同梱しないことで、権利関係と検証対象を分離しています。

## インストール

リリースzipは、既存の beatoraja フォルダ直下へ展開する想定です。展開すると次の形になります。

```text
beatoraja/
  mnir_public_v1/
```

zip内に `beatoraja/` フォルダは含めません。zipを `D:\beatoraja` などの既存beatorajaフォルダへ展開してください。

詳しい使い方は [beatoraja/mnir_public_v1/README.md](beatoraja/mnir_public_v1/README.md) を参照してください。

## ビルド

runner jarを再ビルドする場合:

```powershell
powershell -ExecutionPolicy Bypass -File .\beatoraja\mnir_public_v1\source\headless-runner\build_headless_runner.ps1 -BeatorajaHome D:\beatoraja
```

`-BeatorajaHome` には、ユーザーが所有する `beatoraja.jar` と `jdk\bin\javac.exe` がある beatoraja フォルダを指定します。

ビルド結果は次へ出力されます。

```text
beatoraja/mnir_public_v1/runners/oraja-headless-fast-preflight.jar
```

## ライセンス

このリポジトリのコードは GNU GPL v3 の下で公開します。runner は beatoraja の内部APIへリンクして動作するため、安全側ではGPLv3互換として扱います。

詳細は [NOTICE.md](NOTICE.md) を参照してください。
