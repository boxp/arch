# BOXP-1320: kohako-home で chibi-tts を選べるようにし、現行音声と聴き比べる

## 目的

家の設定「読み上げの声」に、端末のブラウザ内で合成する試用声 chibi-tts（mio・yamato）を足す。既定はコハク（AivisSpeech）のまま。選んだ端末だけ端末内で合成し、選び直せばすぐ戻る。

## 仕様

vault `Projects/kohako-home/tts-trial-voice-spec.md`「端末で合成する試用声 chibi-tts（BOXP-1320）」。

## 実装

1. `prefs.ts`: 声の保存値に `chibi-mio` / `chibi-yamato` を足す（未知はコハク）。
2. `chibi.ts` / `chibi.worker.ts`: Web Worker で chibi-runtime 0.1.0 を読み込み、区切りごとに WAV を返す。Worker が壊れたら作り直し、読み込み失敗は覚えない。読めない区切りは 0.05 秒の無音。
3. `voice.ts`: 合成の差し込み口 `synthesize` を足し、chibi の時は BFF へ送らない。区切り・停止・音量・Web Audio の重ね再生は既存のまま共有。
4. `main.ts` / `home.html`: 選択肢・注記・失敗時の案内。計測は `__kohakoHome.report.chibi`（時間と音声長だけ）。
5. `Dockerfile` + `scripts/fetch-chibi-models.mjs`: catalog が固定する revision からモデルを取り、サイズと SHA-256 を確かめて `/kohako/chibi/` へ同梱（外部サイトへは端末から取りに行かない）。

## 確認

- 単体テスト（仕様の表の例から）。
- ローカルの Chromium で Worker の実合成・初回/再読み込み後の時間・外部通信なしを計測。
- merge・反映後、本番の家の画面で再生と初回/再利用時の発声までの時間を確認し、現行コハクの計測（BOXP-1224）と比べる。

## Lean / TLA+

使わない。声の保存値の写しは入力→出力、読み込みは 1 回の約束の使い回しだけで、順序の規則は既存の読み上げ経路（BOXP-715）をそのまま使うため。
