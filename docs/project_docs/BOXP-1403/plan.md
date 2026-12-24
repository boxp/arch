# BOXP-1403: VRChat の部屋で見えている物を kohako-home の会話へ、接触の OSC は疎通確認に

仕様の正本は Obsidian の `Projects/kohako-home/vrchat-room-spec.md`。

## 作る物

1. 家の `home.html?vrchat=1` だけの試用欄（`apps/kohako-studio`）。
   - 見えている物: 模擬の場面 5 つから選ぶと、コハコの目の位置から見える物の状態値を、その発言の turn の指示にだけ足す。
   - 接触: 本人が始めている間だけ UDP の口を開く（最長 60 分）。許可した真偽 1 つだけを読み、ほかは件数だけ。
   - 本物の部屋の状態値の受け口は作らない（受信対象の拡大は未承認）。
2. 本人の WARP だけが届く道（`terraform/cloudflare/b0xp.io/even-g2-lab/kohako_vrchat_osc.tf`、`k8s/split_tunnel.tf`）。専用の QUIC tunnel、固定 ClusterIP への /32 route、Gateway は本人の身元・UDP 9001 だけ許可。Gateway の UDP proxy が無効なら plan で止まる。
3. boxp/lolice: 固定 ClusterIP の Service、専用 tunnel、NetworkPolicy、BFF の設定。

## 順番

1. この PR を merge・apply（route の先の ClusterIP がまだ無いので、何も届かない）。
2. lolice の PR を merge。BFF は 1 回入れ替わる。
3. 検証用の身元で、本番のコハコと模擬場面の会話を確かめる。接触の口が本人以外に開かないことを確かめる。

## 戻し方

- すぐ止める: 家の画面の「受信を止める」「場面をやめる」。
- 通り道だけ止める: lolice の `kohako-vrchat-osc-tunnel` を replicas 0 にするか、Gateway の allow を `enabled = false`。
- 全部戻す: lolice の PR、この PR の順に revert。保存データは無い。

## 形式検証

Lean・TLA+ は使わない。受け口の状態は 3 つで、並びを実物へ直接流して別に書いた模型と照合する（5 種×3 間隔、長さ 5 まで）。1 プロセスの 1 本の流れで、再送・返事待ちは無い。
