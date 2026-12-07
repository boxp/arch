# knee1122-align.mjs（BOXP-1122）

`knee1122.mjs frames` で撮った変更前・変更後のコマを、区間（立ち・座る・座っている・ぶらぶら・立つ・立ち）ごとにそろえて、同じ番号の連番へ並べ直します。座る・立つは「待ち」（座り具合が動き出す前。椅子が出るまでなど、回によって長さが違う）と「動き」に分け、動き出しのコマを左右でそろえます。短いほうの区間は最後のコマを繰り返し、片方に無い区間は直前のコマを繰り返します。

- 実行: `node knee1122-align.mjs <before の出力先> <after の出力先> <並べ直した出力先>`（並べ直した出力先は無いか空のこと。前回の連番が残らないよう、空でなければ断る）。`align.json` に区間ごとの開始番号とコマ数。
- 動画: `ffmpeg -framerate 30 -i <out>/before/knee/%05d.png -framerate 30 -i <out>/after/knee/%05d.png -filter_complex hstack -c:v libx264 -pix_fmt yuv420p out.mp4`（候補 `seat-knee-7475fd4` の録画は、これに見出しの文字を足したもの）。
- 検証メディアは vault に置きません。
