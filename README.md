# Bitwig Groove Pool

Bitwig Studio 6.1のClip Launcher向けMIDIグルーヴ編集ツール。標準MIDIファイルとAbleton Grooveファイルをテンプレートに、選択中のクリップのノート位置とベロシティを調整する。macOS 14以降（Apple Silicon）向け。

1. XcodeのSwiftツールチェーンとJDK 25以降を用意し、`sh app/build.sh` と `sh controller-extension/build.sh` を実行する。
2. `controller-extension/build/GroovePool.bwextension` を `~/Documents/Bitwig Studio/Extensions/` に置く。Bitwigのコントローラー設定で **Groove Pool** を追加する。
3. `app/build/Groove Pool.app` を開き、Settingsでグルーヴフォルダを指定する。
4. Mix ViewでLauncherのMIDIクリップを選び、アプリでテンプレートを選んで **Preview** を押す。**Commit** で確定し、**Cancel** で元のノートに戻す。確定せずに別のクリップへ移ると元のクリップが自動で復元される。次のクリップにも、同じテンプレートのまま **Preview** を押せる。

旧版から移行する場合は、編集中のクリップを確定または復元してから、アプリとExtensionを両方更新する。接続状態は自動で更新される。切断後は **Reconnect** で再接続できる。

エイリアスは、Bitwig側でリンクを解除してから使う。初版ではノート位置を1/960拍刻みで扱う。負の位置への移動や、同じ位置・ピッチ・チャンネルに重なる編集はエラーとして停止する。

テンプレートはPPQ方式のSMF形式0・1（`.mid`、`.midi`）と、非圧縮またはgzip圧縮のXML形式のAGR（`.agr`）に対応する。

[実装仕様](SPEC.md) · [グルーヴ処理の調査資料](research/RESEARCH.md)
