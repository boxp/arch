# CpMutationLock (BOXP-855)

CP の Plan lock (`/run/lock/boxp-ansible-plan.lock`) を、複数の Plan run と Apply/Upgrade の job が取り合う順序を
TLC で検査する。仕様は Obsidian `Projects/arch-ansible-plan/spec.md` §5.1・§5.5。

- `NoOverlap`: Apply/Upgrade の適用中は、どの CP でも Plan が lock を持たず、CP 上に Plan のモジュールが残っていない。
- `ApplyProgress`: Apply/Upgrade が lock を待ち始めたら、待ち上限の失敗に頼らず適用まで進む (互いに待って止まらない・Plan run が何度来ても飢餓にならない)。

| 版 | 外した決まり | 期待 |
|---|---|---|
| impl | なし (実装どおり) | 両方 ok |
| impl-apply-lock-loss | なし。Apply の適用中に lock を失う | 両方 ok |
| no-recheck-lock-loss | Plan が lock 取得直後に Apply の run を確かめない | Apply の lock 喪失で NoOverlap 違反 |
| no-yield | Apply の run が見えても Plan が新しく lock を取りに行く | ApplyProgress 違反 (飢餓) |
| hold | yield の代わりに旧挙動の hold (止めた Plan を再開しない) | ApplyProgress 違反 (互いに待つ) |
| no-idle-wait | lock 取得時に CP 上の残りモジュールの終了を待たない | NoOverlap 違反 |

縮めたところ: CP 2台・Plan run 2本 (何度でも再来)・Apply 1本。時間 (45分の待ち上限・30秒の API 確認間隔)、
GitHub API の遅延・欠測、SSH 不達は入れていない (Apply の run が見えるかは即時)。lock は `flock` の相互排他だけを持ち、
順番は保証しない (Apply の取得は弱公平)。実装がこの決まりどおりに動くことは
`.github/scripts/ansible-plan-cp-supervisor.test.sh` と `.github/scripts/cp-mutation-lock.test.sh` が受け持つ。

```sh
./run-tlc.sh --fetch /tmp/tla
JAVA=java TLA2TOOLS_JAR=/tmp/tla/tla2tools.jar ./run-tlc.sh
```
