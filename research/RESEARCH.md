# Groove Pool調査結果

## 現在の状況

- **測定完了（Phase 2）**。Base、Quantize、Timing、Velocity、Random、Global Amountの6項目について、実測データと採用モデルが揃った。
- **参照実装と照合完了（Phase 3）**。31件の保存済み測定を照合し、条件全体の比較は許容差内。TimingとRandomの併用では、位置によって残る差がある。[参照実装と照合結果](#参照実装と照合結果)

## 採用するモデルの要約

処理順序は **Quantize → Timing → Random → Velocity**。Baseが各処理のグリッドを決め、Global AmountがTiming・Random・Velocityの強度を調整する。

| 項目 | 採用する挙動 |
| --- | --- |
| [Base](#base) | グリッドごとに最も近いTemplateノートの偏差を使い、ループ長で繰り返す。 |
| [Quantize](#quantize) | 最寄りのグリッドまでの距離に設定率を掛けた分だけ移動する。 |
| [Timing](#timing) | Quantize後の位置で前後のグリッド偏差を補間し、設定率を掛けて加える。 |
| [Velocity](#velocity) | 最終位置のTemplate比率から倍率を計算し、元のベロシティに掛ける。 |
| [Random](#random) | ノートごとの偏差を近似する。幅は設定率とBaseのグリッド幅に比例し、グリッド間の中点付近では大きな偏差が出にくい。 |
| [Global Amount](#global-amount) | TimingとVelocityの実効値を拡大・縮小し、Randomは上限処理を含む近似式で調整する。 |

## 未確定事項

- **Randomと強いTimingの併用**。Timingでグリッド間へ移動したノートの偏差が縮む量。
- **Velocityの境界挙動**。計算値が127を超えた場合の飽和、同じグリッド上の異なる値の候補選択、ループ最後の比率が1を下回る場合の周期境界。
- **Quantizeの等距離の扱い**。元のノートが隣接するグリッドのちょうど中点にある場合の選択。

## 測定環境

測定環境はAbleton Live 12.4.16、MIDIクリップ、120 BPM、4/4。開始位置と長さはLive APIから取得したクリップ内の拍単位で記録した。

## Base

4拍のTemplateを8拍のTestクリップへ適用した。TimingとGlobal Amountは100%、Quantize・Random・Velocityは0%に固定した。1/16では、0.5拍のグリッドに対する候補0.43750拍と0.53125拍のうち、近い0.53125拍が適用された。1.5拍では候補が等距離で、早い方の1.43750拍が適用された。候補がないグリッド上では移動せず、4拍後の同位相では同じ偏差が適用された。[1/16の実測](data/base_straight.json)

この条件で採用するモデルは、Templateの各ノートを最寄りのBaseグリッドに対応付け、グリッドごとに最も近いノートの時間偏差 `p − g` を採用する。同距離では早いノートを選び、空のグリッドの偏差は0とする。偏差はTemplateのループ長を周期として繰り返す。Testノートがグリッド間にある場合は、左右の偏差をその位置で線形補間して元の開始位置に加える。

1/16の18ノートと、入力位置を変えた1/16Tの10ノートで比較し、最大誤差は約0.0000001拍で、許容誤差0.001拍以内だった。同じグリッドの候補選択はSound On Soundの説明と一致した。Timingの強度とQuantizeとの組み合わせはTimingの項目で扱う。[1/16Tの独立確認](data/base_triplet.json) · [比較スクリプト](scripts/analyze.py) · [Sound On Sound](https://www.soundonsound.com/techniques/groove-mechanics)

## Quantize

Timing・Random・Velocityを0%、Global Amountを100%に固定した。1/16のグリッド上と前後に置いた6ノートを各条件で同じ初期位置に戻して測定した。0%では元の位置を維持し、50%では最寄りのグリッドまでの距離の半分、100%ではグリッドまで移動した。[0%](data/quantize_000.json) · [50%](data/quantize_050.json) · [100%](data/quantize_100.json)

最寄りのグリッド位置を `g`、元の位置を `t`、設定値を `Q = Quantize / 100` とすると、採用するモデルは `tq = t + (g - t) × Q`。独立確認では1/16Tと別の6ノートを使い、50%の実測値が同じ式に一致した。全24ノートの最大誤差は表示精度（小数点以下9桁）で0拍で、許容誤差0.001拍以内だった。[独立確認](data/quantize_triplet_050.json) · [比較スクリプト](scripts/analyze.py)

最寄りのBaseグリッドへの事前補正という公式説明と整合する。[Ableton Live 12マニュアル](https://www.ableton.com/en/manual/using-grooves/#adjusting-groove-parameters)

## Timing

Global Amountを100%、RandomとVelocityを0%に固定した。Timing 0%はQuantize 0%の既存測定、100%はBaseの既存測定を使用した。1/16でQuantizeを0%、Timingを50%にすると、同じ18ノートの移動量は、グリッド上・グリッド間ともに100%時の半分だった。最大誤差は約0.00000013拍だった。[Timing 0%](data/quantize_000.json) · [50%](data/timing_050.json) · [100%](data/base_straight.json)

採用するモデルは `tg = tq + (Timing / 100) × D(tq)`。`tq` はQuantize適用後の位置で、`D(x)` はBaseで求めた左右のグリッド偏差を `x` の位置で線形補間した値とする。

別の9ノートでQuantizeとTimingをともに50%にすると、この式の最大誤差は約0.00000013拍だった。偏差をQuantize前の位置で参照する式の最大誤差は0.01904拍、最寄りのグルーヴノート位置に直接補間する式は、候補があるノートで最大0.04248拍だった。許容誤差0.001拍を満たしたモデルは、Quantize後の位置を参照する偏差加算だった。[独立確認](data/timing_quantize_050.json) · [比較スクリプト](scripts/analyze.py)

## Velocity

Timing・Quantize・Randomを0%、Global Amountを100%に固定し、1/8の同じ位置に元のベロシティが異なるノートを配置した。実際のTemplate値は約102.626と127だった。値が約102.626の位置では、+100%で元の18が14.545、120が96.970になった。元の値に比例する変化を観測した。0%は既存の測定を使用した。[−100%](data/velocity_neg100.json) · [−50%](data/velocity_neg050.json) · [0%](data/quantize_000.json) · [+50%](data/velocity_pos050.json) · [+100%](data/velocity_pos100.json)

Templateのグリッド上の比率を `vg / 127` とする。空のグリッドは直前の比率を保持し、周期内の最初のTemplateノートより前は初期値1を使う。隣接グリッドの比率をTestノートの位置で線形補間した値を `r` とすると、`V = Velocity / 100` に対するモデルは `vout = clamp(v × (1 − |V| + |V| × f), 1, 127)`。`f` は正方向で `r`、負方向で `1 − r` とする。

1/16T・−65%の独立入力では、空のグリッドを比率1とした式に最大6.86の誤差が出た。直前の比率を保持する式に修正すると一致し、倍率が切り替わる前後に入力を集めた1/16T・+75%の追加測定28ノートでも最大誤差は約0.0000077だった。MIDI値1の許容差以内で、同じ倍率変化が4拍後にも現れた。[−65%の独立入力](data/velocity_confirmation.json) · [+75%の追加確認](data/velocity_gap_confirmation.json) · [比較スクリプト](scripts/analyze.py)

計算値が1を下回る条件では実測値が1になった。入力127で倍率1の場合は127を維持した。

## Random

Quantize・Timing・Velocityを0%、Global Amountを100%とし、1条件256ノートを1回のCommitで測定した。1/16・100%では開始位置の差が全ノートに記録され、同時発音の32組すべてで組内の偏差が分かれた。100%の観測範囲は1/16で−0.07371〜+0.07428拍、1/8で−0.16113〜+0.15990拍だった。[1/16・100%](data/random_100.json) · [1/8・100%](data/random_eighth_100.json)

| Base | Random | 配置 | 絶対偏差の実測P95（拍） | モデルP95（拍） |
| --- | ---: | --- | ---: | ---: |
| 1/16 | 0% | グリッド上 | 0 | 0 |
| 1/16 | 50% | グリッド上 | 0.03170 | 0.03479 |
| 1/16 | 100% | グリッド上 | 0.06959 | 0.06959 |
| 1/8 | 100% | グリッド上 | 0.14524 | 0.13918 |
| 1/8 | 75% | グリッド間の中点 | 0.08221 | 0.08531 |
| 1/8 | 75% | グリッド上・4分の1地点・中点 | 0.09621 | 0.09830 |

別配置の75%で、グリッド上と同じ幅を使うモデルはP95を約27%過大に見積もった。同じ75%で位置を混ぜた追加測定では、位置別のP95はグリッド上0.09880拍、4分の1地点0.09921拍、中点0.08951拍だった。中点付近で大きな偏差が少なくなる傾向を近似に含めた。[0%](data/random_000.json) · [50%](data/random_050.json) · [別配置75%](data/random_confirmation.json) · [グリッド位置比較](data/random_grid_phase.json)

単独測定では、各ノートに対し独立な一様乱数 `u1, u2 ∈ [−1, 1]` を取り、時間偏差を `δ = 0.293 × B × R × ((1 − w) × u1 + w × u2)` とする近似を検証した。`B` はBaseのグリッド幅（拍）、`R = Random / 100`、`d` は最寄りのグリッドまでの距離を `B` で割った値、`w = 2d²`。グリッド上では乱数1つ、中点では2つの平均に相当する。各条件のP95は実測値の±10%以内で、最大相対誤差は9.76%だった。統合した参照実装では、同じ重み付けを使い、振幅を下記の実測基準で補間する。[比較スクリプト](scripts/analyze.py) · [統合時の振幅](#参照実装と照合結果)

## Global Amount

`A = Global Amount / 100` とする。0・50・100・130%の実測ではQuantizeの強度は変わらず、Timingの実効値は `T × A`、Velocityの実効値は `V × A` で説明できた。0%でもQuantize 50%は作用した。130%ではTimingが100%時の1.3倍になり、Velocityの負方向では倍率適用後の出力が下限の1に達した。決定論的な4条件の最大誤差は開始位置0.00000014拍未満、ベロシティ0.00002未満だった。[0%](data/global_deterministic_000.json) · [50%](data/global_deterministic_050.json) · [100%](data/global_deterministic_100.json) · [130%](data/global_deterministic_130.json)

Randomでは、実効強度を `min(R × A, 1)` とし、その強度で求めた偏差に `A` を掛ける近似を採用する。Random 100%でGlobal Amount 50%の場合は偏差が約4分の1になり、130%の場合は約1.3倍になった。130%でRandomを50%にした追加測定では、偏差の最大値は約0.062拍で、`R × A` の積に上限を適用する式と整合した。P95の比較値は、Global Amount 100%のRandom実測値（0・50・100%）を実効強度に応じて補間し、外側の `A` を掛けて求めた。[Random 100%の基準値](data/random_100.json) · [130%・Random 50%](data/global_random_130_r50.json)

| Global Amount | Random | 実測P95（拍） | 比較値P95（拍） |
| ---: | ---: | ---: | ---: |
| 0% | 100% | [0](data/global_random_000.json) | 0 |
| 50% | 100% | [0.01653](data/global_random_050.json) | 0.01585 |
| 100% | 100% | [0.06959](data/random_100.json) | 0.06959 |
| 130% | 100% | [0.08739](data/global_random_130.json) | 0.09047 |
| 130% | 50% | [0.05212](data/global_random_130_r50.json) | 0.05599 |

別の256ノートにGlobal Amount 75%で全効果を組み合わせると、QuantizeとTimingの予測を差し引いた残差のP95は0.04076拍で、比較値0.04151拍の±10%以内だった。Velocityの参照位置を最終開始位置とすると最大誤差は約0.000014で、Timing直後の位置を使った場合の最大誤差は約1.17だった。採用する順序は **Quantize → Timing → Random → Velocity** とする。[独立確認](data/global_confirmation_075.json) · [比較スクリプト](scripts/analyze.py)

Global Amount 130%でQuantizeとTimingを100%、Randomを50%にした追加測定では、Timingでグリッド間へ移動した組のP95は0.03038〜0.03298拍、グリッド上に残った組は0.05890〜0.05915拍だった。Randomの参照位置をTiming適用後とする仮説は組間の傾向を説明するが、Random単独の近似から計算したグリッド間の偏差は実測より大きかった。[参照位置の追加測定](data/global_random_phase_130.json)

## 参照実装と照合結果

[`GrooveModel`](scripts/groove_model.py) にTemplateと各パラメーターを渡し、`apply` にMIDIノートの辞書を渡すと、開始位置とベロシティを計算して返す。拍単位の入力を使い、その他のノート情報は保持する。Templateのループ長はBaseのグリッド幅の整数倍とする。`random.Random` を引数で渡すと、同じシードで同じ出力を得られる。

```python
from random import Random
from scripts.groove_model import GrooveModel

model = GrooveModel(
    measurement["groove"],
    measurement["parameters"],
    loop_start=measurement["before"]["loop_start"],
)
notes = model.apply(measurement["before"]["notes"], rng=Random(42))
```

参照実装は、グリッド上で測ったRandom 0・50・100%のP95を実効強度に応じて線形補間し、一様乱数の半幅に換算する。Timing後の開始位置を使って2乱数の重みを計算し、Global Amountの外側の倍率を掛ける。等距離のQuantize先は参照実装の選択として早い方にそろえた。Templateノートがグリッドの中点にある例では、この規則で既存のCommit確認データの開始位置を再現できた。[Commit確認](data/phase1_commit_check.json)

照合は `uv run --locked scripts/analyze.py --mode replay data/*.json` で再実行できる。Randomを含む条件のVelocityは、Liveで測った最終開始位置を参照して比較した。RandomのP95は、参照実装が定義する分布から計算した。[照合スクリプト](scripts/analyze.py)

| 比較対象 | 最大誤差 | 許容差 |
| --- | ---: | ---: |
| 開始位置（決定論的な21条件） | 0.000000131拍 | 0.001拍 |
| ベロシティ（全31条件） | 0.000020 | MIDI値1 |
| RandomのP95（10条件、各256ノート全体） | 7.42% | 10% |

RandomとTimingを組み合わせた条件では、入力位置ごとのP95も出力する。Global Amount 130%の追加測定でTimingによりグリッド間へ移動した組の実測P95は0.03038〜0.03298拍で、参照実装の予測は0.04620拍だった。この組み合わせの縮小量は参照実装に追加していない。[130%の位置別測定](data/global_random_phase_130.json)
