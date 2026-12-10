# Bitwig Studio 6.1 Controller API検証

リポジトリのルートで `sh controller-extension/probe/build.sh` を実行すると、`controller-extension/build/probe/GroovePoolAPIProbe.bwextension` が生成される。Bitwigのコントローラー設定に **Groove Pool API Probe** を追加し、新規のテストプロジェクトで使う。

ArrangerとLauncherそれぞれに空クリップを2つ作る。最初のクリップを選択し、`Seed` でテストノートを作り、`Test` でベロシティ変更、ノート移動、復元を実行する。2つ目の空クリップで `Test` を押すと、テストノートがないため書き込みを拒否する。結果は `/tmp/groove-pool-api-probe-*.log` に出力される。

## 実機結果

Bitwig Studio 6.1、Controller API 25。ArrangerとLauncherの両方で同じ結果を確認した。

| 操作 | 結果 |
| --- | --- |
| グリッド外の開始位置の取得・移動・復元 | `setStepSize(1.0 / 960)` と `moveStep` で `17 → 28 → 17` ステップ。検証したステップ幅は約0.001042拍。 |
| ベロシティのみの変更・復元 | `NoteStep.setVelocity` で `0.755906 → 0.250000 → 0.755906`。ベロシティのみを変更した段階では開始位置を維持。 |
| ノート属性 | ピッチ、ノート長、MIDIチャンネルを維持。クリップのループ範囲と、同じクリップ内の確認用ノートも変化なし。 |

Launcherでは `CursorTrack.createLauncherCursorClip` で作ったカーソルを固定し、`clipLauncherSlot().createEqualsValue(...)` を使用した。元のスロット、別のスロット、元のスロットの順で `true → false → true` を確認した。`Clip` プロキシ同士を直接比較した結果は、3回とも `false` だった。

## Launcherの差し替えとエイリアス

- 固定したスロットに別のクリップを上書きすると、スロットの一致は維持され、`hasContent` の通知は増えなかった。`isPinned()` は `true` から `false` になった。この操作では、スロットの一致に加えて固定状態を確認すれば差し替えを検出できる。
- 異なるスロットにあるエイリアスのノートを `NoteStep.setVelocity` で変更すると、固定して観測していたリンク元にも `0.755906 → 0.25 → 0.755906` が反映された。6.1の同梱公開APIで、編集前にエイリアスを判定する方法は確認できなかった。

実機確認は、検証用Extensionで作ったノートと上記のステップ幅に限る。細かいステップ幅の下限、ステップの間に位置する既存ノートの精度、上記以外のノート属性の保持は未測定。

## Arrangerの対象識別

同じトラックの1小節目と3小節目に、同じ名前・ノート内容の独立したクリップAとBを用意した。`Inspect` でA、B、Aの順に選択を観測し、最後にAを選択したまま再生開始位置を3小節目に移した。

| 観測時の操作 | 2つのArrangerカーソルの比較 | 再生開始位置（拍） | 前回以降のノート通知数 |
| --- | --- | ---: | ---: |
| Aを選択 | `true` | 0 | 初回読み込み |
| Bを選択 | `true` | 8 | 0 |
| Aを再選択 | `true` | 0 | 0 |
| Aを選択したまま再生開始位置を変更 | `true` | 8 | 0 |

いずれも、トラック番号、クリップ内の再生範囲とループ範囲、取得したノート情報は同じだった。`createArrangerCursorClip` が返したオブジェクトは実機で `CursorClip` および `PinnableCursorClip` として扱えなかった。2つのカーソルの比較結果は選択を切り替えても変わらず、再生開始位置は選択中のクリップと独立して変えられた。

6.1の公開Controller APIで元のArrangerクリップを固定するか、安定して識別する方法は確認できなかった。同一内容の別クリップへの書き込みを防げることが確認できないため、ArrangerのCancel実装は保留する。
