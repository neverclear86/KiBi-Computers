#!/usr/bin/env bash
# CI の Gradle の取得の回し直しを延ばす（#1051）。setup-gradle（キャッシュの復元）の後、./gradlew の段より前に呼ぶ。
#
# 背景: PR #1048 の run 46155975422（attempt 1）で、assemble が Maven Central（repo.maven.apache.org）の
# HTTP 429 (Too Many Requests) で依存の jar を取れずに 45 秒で落ちた（attempt 2 は同じキャッシュで通った）。
# Gradle は 408・429 を一時的な失敗として回し直すが、既定は 3 回・最初の待ち 1000 ms で毎回 2 倍（待ちの合計は約 3 秒）で、
# Maven Central のレート制限をやり過ごすには短い。
#
# 値: 試行 6 回・最初の待ち 5000 ms（待ちは最大 5+10+20+40+80 = 155 秒。取得ごとに並列で待つので、ふだんのジョブの時間は変わらない）。
# 404・401・403 は回し直されないので、本当にない依存や設定の誤りが遅く見えることはない。
#
# 副作用（障害のときは遅くなる）: Gradle の一時的な失敗の判定（NetworkingIssueVerifier）は、408・429 のほかに 5xx と、
# ソケットのタイムアウト・接続の失敗（名前解決の失敗を含む）も回し直す。リポジトリが落ちているときや名前解決に失敗するときは、
# 取得ごとの待ちが約 3 秒（既定: 3 回・1000 ms 始まり）から最大 155 秒に延びる。取得が順番に進む段では、待ちが積み上がって、
# 失敗が出るまでの時間が長くなる（assemble・core-test のジョブの中での話。ジョブの上限は各ジョブの timeout-minutes）。
# 429 を待ち抜ける利点との引き換えで、この遅れは許容している。ふだん（取得が成功するとき）の時間は変わらない。
#
# 名前は Gradle の内部のシステムプロパティ（Gradle 9.8.2 の NetworkOperationBackOffAndRetry が Integer.getInteger で読む。
# 判定は NetworkingIssueVerifier.isTransientClientError）。Gradle を上げたら、名前が変わっていないかを確かめ直す
# （変わっても既定に戻るだけで、ビルドは壊れない）。
# デーモンの JVM が読むので GRADLE_OPTS（ランチャーの JVM）では効かない。ユーザーホームの gradle.properties の systemProp. で渡す。
# このファイルは setup-gradle のキャッシュの対象（caches など）に入らないので、保存されて残ることはない。
# リポジトリのルートの gradle.properties には書かない（手元の開発を変えない。CI だけの設定にする）。
set -euo pipefail

home="${GRADLE_USER_HOME:-$HOME/.gradle}"
mkdir -p "$home"
props="$home/gradle.properties"

# 前の行で終わっていないファイルに足すと、最後の行とつながるので、改行を補う
if [ -s "$props" ] && [ -n "$(tail -c 1 "$props")" ]; then
  echo >> "$props"
fi
cat >> "$props" <<'EOF'
# #1051: lengthen network retries for HTTP 429 from Maven Central (.github/scripts/configure-gradle-network-retry.sh)
systemProp.org.gradle.internal.network.retry.max.attempts=6
systemProp.org.gradle.internal.network.retry.initial.backOff=5000
EOF

echo "Gradle のネットワークの回し直しを設定した: $props"
grep -n 'org.gradle.internal.network.retry' "$props"
