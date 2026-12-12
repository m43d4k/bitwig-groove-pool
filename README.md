# Bitwig Groove Pool

Ableton LiveのGroove Poolを実測に基づいて再現した、Bitwig Studio向けのグルーヴ編集ツール。

MIDI・AGRファイルをグルーヴテンプレートとして使用し、MIDIクリップを同じトラックにコピーして、タイミングとベロシティを調整する。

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

更新時はアプリとExtensionの両方を入れ替える。旧版で編集を開いている場合は、旧版で編集を終えてから入れ替える。

## 使い方

1. BitwigのMix ViewでClip LauncherのMIDIクリップを選択する。
2. アプリでグルーヴテンプレートを選択し、パラメーターを調整する。
3. **Apply** を押す。同じトラックの空きスロットに適用済みのコピーが作られる。

コピーの名前は `元のクリップ名 · グルーヴ名`。元が無名ならグルーヴ名を使い、同名がある場合は `(2)` から番号を付ける。元のクリップを選んだまま再度Applyすると、別のコピーを作れる。

同じトラックに空きがない場合は、空きスロットを用意してからApplyする。コピー作成後に適用が失敗した場合は、出力先のクリップを確認する。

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

AGRを選択すると、ファイルに保存されているBase・Quantize・Timing・Random・Velocityが読み込まれる。MIDIの選択時やAGRに設定がない項目には、アプリで手動設定した値が使われる。Amountはアプリで調整する。

## グルーヴライブラリ

対応ファイル形式：

- MIDI（`.mid`、`.midi`）：PPQ方式のSMF形式0・1
- Ableton Groove（`.agr`）：非圧縮またはgzip圧縮のXML形式

Settingsで指定したフォルダの階層がそのまま表示される。

- Search templates：ファイル名で検索
- Reload：ファイル一覧と選択中のテンプレートを更新
- Favorites：星ボタンでお気に入りに登録・解除。複製アイコンから直接Apply

ファイルを追加・削除・差し替えた場合はReloadを押す。差し替えた内容は次回のApplyから反映される。

## Settings

- グルーヴファイルの格納フォルダ
- Keep editor window in front：ウィンドウを最前面に表示

Bitwigとの接続が切れた場合はReconnectを押す。

## 制約

- Clip LauncherのMIDIクリップ1つを対象とする。Arrangerクリップとオーディオクリップには対応しない。
- テンプレートのループ長はBaseのグリッド幅の整数倍である必要がある。
- Controller Extensionでのノート位置の分解能は1/9600拍。
- 移動で同じピッチ・MIDIチャンネルのノートが重なる箇所では、開始位置を維持するため、Bitwigが移動時に調整したノート長を使う。
- 負の位置への移動、同一位置・ピッチ・MIDIチャンネルへの重複など、Controller APIで安全に処理できない移動はエラーとなる。

## 技術資料

- [実装仕様](SPEC.md)
- [グルーヴアルゴリズムの調査結果](research/RESEARCH.md)
