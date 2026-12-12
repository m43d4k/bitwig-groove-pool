# Bitwig Groove Pool

Ableton LiveのGroove Poolを実測に基づいて再現した、Bitwig Studio向けのグルーヴ編集ツール。

MIDI・AGRファイルをグルーヴテンプレートとして使用し、MIDIクリップのタイミングとベロシティを調整できる。変更はBitwig上で確認でき、Commitするまでは元の状態に戻せる。

## 動作環境

- macOS 14以降（Apple Silicon）
- Bitwig Studio 6.1

## ビルド

Swift 6.0以降のXcodeツールチェーンとJDK 25以降が必要。

リポジトリのルートで以下を実行する。

```sh
sh app/build.sh
sh controller-extension/build.sh
```

## インストール

1. `controller-extension/build/GroovePool.bwextension` を `~/Documents/Bitwig Studio/Extensions/` に配置する。
2. Bitwigのコントローラー設定で `Groove Pool` を追加する。
3. `app/build/Groove Pool.app` を起動する。
4. Settingsでグルーヴファイルを格納したフォルダを指定する。

更新時は編集中のクリップをCommitまたはCancelし、アプリとExtensionの両方を入れ替える。

## 使い方

1. BitwigのMix ViewでClip LauncherのMIDIクリップを選択する。
2. アプリでグルーヴテンプレートを選択し、Previewを押す。
3. 各パラメーターを調整する。変更はクリップに反映される。
4. Commitで確定するか、Cancelで元の状態に戻す。

別のテンプレートを試す場合は、選択して再度Previewを押す。変更は常に適用前のノートを基準に計算されるため、グルーヴが重複して適用されることはない。

Commitせずに別のクリップへ移動すると、元のクリップは自動的に復元される。

編集中のクリップをBitwigが見失った場合は、**End Without Restoring** を押して確認すると、次のクリップをPreviewできる。すでにBitwigに反映されたノートの変更はそのまま残る。

## パラメーター

| パラメーター | 説明 | 初期値 |
| --- | --- | ---: |
| Base | グルーヴ処理の基準となるグリッド | 1/16 |
| Quantize | 元のノートを基準グリッドに近づける | 0% |
| Timing | グルーヴのタイミングを適用する | 100% |
| Random | ノートごとにランダムな時間偏差を加える | 0% |
| Velocity | グルーヴの強弱を元のベロシティに反映する。負の値では強弱が反転する | 0% |
| Amount | Timing・Random・Velocityの適用強度を一括調整する | 100% |

Quantize・Timing・Randomは0〜100%、Velocityは−100〜100%、Amountは0〜130%の範囲で調整できる。

## グルーヴライブラリ

対応ファイル形式：

- MIDI（`.mid`、`.midi`）：PPQ方式のSMF形式0・1
- Ableton Groove（`.agr`）：非圧縮またはgzip圧縮のXML形式

Settingsで指定したフォルダの階層がそのまま表示される。

- Search templates：ファイル名で検索
- Reload：ファイル一覧と選択中のテンプレートを更新
- Favorites：星ボタンでお気に入りに登録・解除。再生ボタンで直接Preview

ファイルを追加・削除・差し替えた場合はReloadを押す。差し替えた内容は次回のPreviewから反映される。

## Settings

- グルーヴファイルの格納フォルダ
- Keep editor window in front：ウィンドウを最前面に表示

Bitwigとの接続が切れた場合はReconnectを押す。

## 制約

- Clip LauncherのMIDIクリップ1つを対象とする。Arrangerクリップとオーディオクリップには対応しない。
- エイリアスクリップは、Bitwig側でリンクを解除してから使用する。
- テンプレートのループ長はBaseのグリッド幅の整数倍である必要がある。
- Controller Extensionでのノート位置の分解能は1/9600拍。
- 移動で同じピッチ・MIDIチャンネルのノートが重なると、Bitwigが先行ノートを次の開始位置まで短縮する場合がある。
- 負の位置への移動、同一位置・ピッチ・MIDIチャンネルへの重複など、Controller APIで安全に処理できない移動はエラーとなる。

## 技術資料

- [実装仕様](SPEC.md)
- [グルーヴアルゴリズムの調査結果](research/RESEARCH.md)
