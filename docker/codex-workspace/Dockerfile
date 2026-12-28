FROM ubuntu:26.04@sha256:c098726dd9b9733f3e885f8de0ef375206a311b0a317eadc40d347b1115fb944

# Keep pinned versions here covered by renovate.json5 customManagers when adding new tools.
ARG CODEX_VERSION=0.180.0
ARG CLAUDE_CODE_VERSION=2.1.358
# BOXP-735: official Grok Build CLI (xai-security). Used only for the Owner's device-code
# login on codex-auth and the isolated X read check; never with XAI_API_KEY.
ARG GROK_CLI_VERSION=1.0.120
ARG EVEN_TERMINAL_VERSION=0.20.2
ARG PI_AGENT_VERSION=1.11.0
ARG OBSIDIAN_HEADLESS_VERSION=0.0.14
ARG GH_VERSION=2.108.0
ARG GHQ_VERSION=1.12.0
ARG GWQ_VERSION=0.2.0
# BOXP-1379: push 前ローカル検証の道具は、各リポジトリの aqua の設定の版で動かす。
ARG AQUA_VERSION=2.66.7
ARG CEEKER_VERSION=0.5.0
ARG BABASHKA_VERSION=1.13.232
ARG LAZYGIT_VERSION=0.69.0
ARG YAZI_VERSION=26.9.1
ARG CURSOR_AGENT_VERSION=2026.06.12-19-59-36-f6aba9a
# BOXP-630: Google Antigravity CLI (agy). Pinned to the release manifest
# (https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_amd64.json)
# and verified with its sha512. Update all three values together.
ARG ANTIGRAVITY_CLI_VERSION=1.6.4
ARG ANTIGRAVITY_CLI_BUILD=4620199824064512
ARG ANTIGRAVITY_CLI_SHA512=ec5844c3130cd78b9ccdb10ec9bf6f6ec960933b4cc3efe7c23c6a80b4635591d2a4b3cc9d8e25c5afe0b60adddca3452cbea67112bade42f09240ad5e1d3272
# BOXP-634: xterm.js for the auth gateway page, served from the image (no CDN).
# sha512 = the npm registry dist.integrity of each tarball (hex). Update together.
ARG XTERM_VERSION=5.5.0
ARG XTERM_SHA512=86a24761a41be4ea6d36e9e7c809e41f233c6828d9d4c1080d342ed6221b6d30ffc68a6cf75341e72ab564afdd0b62436d55ad176df352d97d244d8dab04fcec
ARG XTERM_ADDON_FIT_VERSION=0.10.0
ARG XTERM_ADDON_FIT_SHA512=5056240e6e0751a85fda59c4c87be2a39d5334688b2baea6a8fd89a004f2ee14597976863110ebd34262485ee6eb7bd1e562804c5eb4e721208092acc3426931
ARG KUBECTL_VERSION=1.38.0
ARG KUSTOMIZE_VERSION=5.8.3
ARG NODE_MAJOR=26
# BOXP-851: Poteto official pstack (cursor/plugins). Claude Code loads the generated
# harness/pstack/claude-code tree, only for tickets with `agent-plugins: pstack`.
# Update by changing the commit (pstack 0.15.49 at this commit).
ARG PSTACK_COMMIT=6e5454d3122958dd6a90e7299668a37cf2440ec3

ENV DEBIAN_FRONTEND=noninteractive
ENV CODEX_TASK_BOARD_CLAUDE_BIN=/usr/bin/claude
# BOXP-405: run 開始時に AiOps* アラートを Grafana datasource proxy 経由で read-only に読むための
# monitoring Prometheus datasource uid（secret ではない）。token/URL は既存の runner 環境変数を使う。
# lolice の deployment env へ足すと image 更新と別の rollout が増えるため image 側で既定値を持つ。
ENV CODEX_TASK_BOARD_AI_OPS_ALERTS_DATASOURCE_UID=P1809F7CD0C75ACF3
SHELL ["/bin/bash", "-o", "pipefail", "-c"]

# BOXP-501: archive.ubuntu.com が DNS で引けない障害 (2026-11-11, CI/cluster 両方で再現) を受け、
# Owner 承認のうえ本体 archive の取得先だけを公式国内ミラー (山形大学) へ切り替える。
# security.ubuntu.com は変更しない。署名 (InRelease) 検証は apt 既定のまま有効。
# base image に ca-certificates が無いため http を使う (完全性は Ubuntu archive 署名で担保)。
# 戻し方: --build-arg UBUNTU_ARCHIVE_MIRROR=http://archive.ubuntu.com/ubuntu/ または本 ARG 既定値を戻す。
ARG UBUNTU_ARCHIVE_MIRROR=http://linux.yz.yamagata-u.ac.jp/ubuntu/
RUN sed -i "s|http://archive.ubuntu.com/ubuntu/\\?|${UBUNTU_ARCHIVE_MIRROR}|g" /etc/apt/sources.list.d/ubuntu.sources \
    && grep -q "^URIs: ${UBUNTU_ARCHIVE_MIRROR}$" /etc/apt/sources.list.d/ubuntu.sources

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
      bash-completion \
      build-essential \
      ca-certificates \
      chromium \
      curl \
      fzf \
      git \
      gnupg \
      gzip \
      jq \
      less \
      lsb-release \
      locales \
      mosh \
      openssh-server \
      python3 \
      ripgrep \
      sudo \
      tar \
      tini \
      tmux \
      unzip \
      util-linux \
      vim \
      xz-utils \
    && install -d -m 0755 /etc/apt/keyrings \
    && curl -fsSL https://deb.nodesource.com/gpgkey/nodesource-repo.gpg.key \
      | gpg --dearmor -o /etc/apt/keyrings/nodesource.gpg \
    && echo "deb [signed-by=/etc/apt/keyrings/nodesource.gpg] https://deb.nodesource.com/node_${NODE_MAJOR}.x nodistro main" \
      > /etc/apt/sources.list.d/nodesource.list \
    && apt-get update \
    && apt-get install -y --no-install-recommends nodejs \
    && rm -rf /var/lib/apt/lists/*

# BOXP-259: eMudhra (emSign) 中間CA秘密鍵侵害への対応。上の apt レイヤーで入る
# ca-certificates が 20260816ubuntu0.26.04.1 以降 (emSign ECC Root CA - G3 と
# Comodo AAA Services root を無効化) であることを、設定と bundle の指紋の両方で検証する。
RUN set -eux; \
    dpkg --compare-versions "$(dpkg-query -W -f '${Version}' ca-certificates)" ge 20260816ubuntu0.26.04.1; \
    if grep -qE '^mozilla/(emSign_ECC_Root_CA_-_G3|Comodo_AAA_Services_root)\.crt' /etc/ca-certificates.conf; then \
      echo 'emSign ECC Root CA - G3 / Comodo AAA Services root still enabled in ca-certificates.conf' >&2; exit 1; fi; \
    if awk 'BEGIN{c=0} /BEGIN CERT/{c++} {print > ("/tmp/cacheck-" c ".pem")}' /etc/ssl/certs/ca-certificates.crt \
       && for f in /tmp/cacheck-*.pem; do openssl x509 -in "$f" -noout -fingerprint -sha256; done \
          | grep -qiE '86:A1:EC:BA:08:9C:4A:8D:3B:BE:27:34:C6:12:BA:34:1D:81:3E:04:3C:F9:E8:A8:62:CD:5C:57:A3:6B:BE:6B|D7:A7:A0:FB:5D:7E:27:31:D7:71:E9:48:4E:BC:DE:F7:1D:5F:0C:3E:0A:29:48:78:2B:C8:3E:E0:EA:69:9E:F4'; then \
      echo 'emSign ECC Root CA - G3 / Comodo AAA Services root still trusted' >&2; exit 1; fi; \
    rm -f /tmp/cacheck-*.pem

RUN npm install -g \
      "@openai/codex@${CODEX_VERSION}" \
      "@anthropic-ai/claude-code@${CLAUDE_CODE_VERSION}" \
      "@xai-official/grok@${GROK_CLI_VERSION}" \
      "@evenrealities/even-terminal@${EVEN_TERMINAL_VERSION}" \
      "@earendil-works/pi-coding-agent@${PI_AGENT_VERSION}" \
      "obsidian-headless@${OBSIDIAN_HEADLESS_VERSION}" \
    && npm cache clean --force

RUN set -eux; \
    download() { curl --retry 5 --retry-all-errors --connect-timeout 30 --max-time 300 -fsSL "$1" -o "$2"; }; \
    tmp="$(mktemp -d)"; \
    download "https://github.com/cli/cli/releases/download/v${GH_VERSION}/gh_${GH_VERSION}_linux_amd64.tar.gz" "$tmp/gh.tar.gz"; \
    tar -xzf "$tmp/gh.tar.gz" -C "$tmp"; \
    install -m 0755 "$(find "$tmp" -type f -path '*/bin/gh' | head -n 1)" /usr/local/bin/gh; \
    download "https://github.com/x-motemen/ghq/releases/download/v${GHQ_VERSION}/ghq_linux_amd64.zip" "$tmp/ghq.zip"; \
    unzip -q "$tmp/ghq.zip" -d "$tmp/ghq"; \
    install -m 0755 "$(find "$tmp/ghq" -type f -name ghq | head -n 1)" /usr/local/bin/ghq; \
    download "https://github.com/d-kuro/gwq/releases/download/v${GWQ_VERSION}/gwq_Linux_x86_64.tar.gz" "$tmp/gwq.tar.gz"; \
    tar -xzf "$tmp/gwq.tar.gz" -C "$tmp"; \
    install -m 0755 "$(find "$tmp" -type f -name gwq | head -n 1)" /usr/local/bin/gwq; \
    download "https://github.com/aquaproj/aqua/releases/download/v${AQUA_VERSION}/aqua_linux_amd64.tar.gz" "$tmp/aqua.tar.gz"; \
    tar -xzf "$tmp/aqua.tar.gz" -C "$tmp" aqua; \
    install -m 0755 "$tmp/aqua" /usr/local/bin/aqua; \
    download "https://github.com/boxp/ceeker/releases/download/v${CEEKER_VERSION}/ceeker-linux-amd64.tar.gz" "$tmp/ceeker.tar.gz"; \
    tar -xzf "$tmp/ceeker.tar.gz" -C "$tmp"; \
    install -m 0755 "$tmp/ceeker-linux-amd64" /usr/local/bin/ceeker; \
    download "https://github.com/babashka/babashka/releases/download/v${BABASHKA_VERSION}/babashka-${BABASHKA_VERSION}-linux-amd64-static.tar.gz" "$tmp/bb.tar.gz"; \
    tar -xzf "$tmp/bb.tar.gz" -C "$tmp"; \
    install -m 0755 "$(find "$tmp" -type f -name bb | head -n 1)" /usr/local/bin/bb; \
    download "https://github.com/jesseduffield/lazygit/releases/download/v${LAZYGIT_VERSION}/lazygit_${LAZYGIT_VERSION}_linux_x86_64.tar.gz" "$tmp/lazygit.tar.gz"; \
    tar -xzf "$tmp/lazygit.tar.gz" -C "$tmp"; \
    install -m 0755 "$(find "$tmp" -type f -name lazygit | head -n 1)" /usr/local/bin/lazygit; \
    download "https://github.com/sxyazi/yazi/releases/download/v${YAZI_VERSION}/yazi-x86_64-unknown-linux-gnu.zip" "$tmp/yazi.zip"; \
    unzip -q "$tmp/yazi.zip" -d "$tmp/yazi"; \
    install -m 0755 "$(find "$tmp/yazi" -type f -name yazi | head -n 1)" /usr/local/bin/yazi; \
    install -m 0755 "$(find "$tmp/yazi" -type f -name ya | head -n 1)" /usr/local/bin/ya; \
    download "https://dl.k8s.io/release/v${KUBECTL_VERSION}/bin/linux/amd64/kubectl" "$tmp/kubectl"; \
    install -m 0755 "$tmp/kubectl" /usr/local/bin/kubectl; \
    download "https://github.com/kubernetes-sigs/kustomize/releases/download/kustomize/v${KUSTOMIZE_VERSION}/kustomize_v${KUSTOMIZE_VERSION}_linux_amd64.tar.gz" "$tmp/kustomize.tar.gz"; \
    tar -xzf "$tmp/kustomize.tar.gz" -C "$tmp"; \
    install -m 0755 "$tmp/kustomize" /usr/local/bin/kustomize; \
    rm -rf "$tmp"

RUN set -eux; \
    tmp="$(mktemp -d)"; \
    curl --retry 5 --retry-all-errors --connect-timeout 30 --max-time 300 -fsSL \
      "https://downloads.cursor.com/lab/${CURSOR_AGENT_VERSION}/linux/x64/agent-cli-package.tar.gz" \
      -o "$tmp/cursor-agent.tar.gz"; \
    rm -rf /opt/cursor-agent; \
    mkdir -p /opt/cursor-agent; \
    tar --strip-components=1 -xzf "$tmp/cursor-agent.tar.gz" -C /opt/cursor-agent; \
    ln -sf /opt/cursor-agent/cursor-agent /usr/local/bin/cursor-agent; \
    ln -sf /opt/cursor-agent/cursor-agent /usr/local/bin/agent; \
    rm -rf "$tmp"

# BOXP-630: the official binary only. Login stays with the Owner (interactive
# `agy` once in the workspace); nothing here configures credentials.
RUN set -eux; \
    tmp="$(mktemp -d)"; \
    curl --retry 5 --retry-all-errors --connect-timeout 30 --max-time 600 -fsSL \
      "https://storage.googleapis.com/antigravity-public/antigravity-cli/${ANTIGRAVITY_CLI_VERSION}-${ANTIGRAVITY_CLI_BUILD}/linux-x64/cli_linux_x64.tar.gz" \
      -o "$tmp/agy.tar.gz"; \
    echo "${ANTIGRAVITY_CLI_SHA512}  $tmp/agy.tar.gz" | sha512sum -c -; \
    rm -rf /opt/antigravity-cli; \
    mkdir -p /opt/antigravity-cli; \
    tar -xzf "$tmp/agy.tar.gz" -C /opt/antigravity-cli antigravity; \
    chmod 0755 /opt/antigravity-cli/antigravity; \
    ln -sf /opt/antigravity-cli/antigravity /usr/local/bin/agy; \
    rm -rf "$tmp"

# BOXP-851: fetch exactly PSTACK_COMMIT; the checked-out HEAD must equal it.
RUN set -eux; \
    tmp="$(mktemp -d)"; \
    git -C "$tmp" init -q; \
    git -C "$tmp" remote add origin https://github.com/cursor/plugins.git; \
    git -C "$tmp" fetch -q --depth 1 origin "${PSTACK_COMMIT}"; \
    git -C "$tmp" checkout -q FETCH_HEAD; \
    test "$(git -C "$tmp" rev-parse HEAD)" = "${PSTACK_COMMIT}"; \
    test -f "$tmp/harness/pstack/claude-code/.claude-plugin/plugin.json"; \
    rm -rf /opt/codex-workspace/plugins/pstack; \
    mkdir -p /opt/codex-workspace/plugins; \
    cp -a "$tmp/harness/pstack/claude-code" /opt/codex-workspace/plugins/pstack; \
    printf "%s\n" "${PSTACK_COMMIT}" > /opt/codex-workspace/plugins/pstack/.source-commit; \
    chown -R root:root /opt/codex-workspace/plugins; \
    chmod -R go-w /opt/codex-workspace/plugins; \
    rm -rf "$tmp"

RUN locale-gen en_US.UTF-8 \
    && if getent group 1000 >/dev/null; then \
      existing_group="$(getent group 1000 | cut -d: -f1)"; \
      if [ "$existing_group" != "boxp" ]; then groupmod --new-name boxp "$existing_group"; fi; \
    else \
      groupadd --gid 1000 boxp; \
    fi \
    && if getent passwd 1000 >/dev/null; then \
      existing_user="$(getent passwd 1000 | cut -d: -f1)"; \
      usermod --login boxp --home /home/boxp --gid 1000 --move-home "$existing_user"; \
    else \
      useradd --create-home --shell /bin/bash --uid 1000 --gid 1000 boxp; \
    fi \
    && usermod -aG sudo boxp \
    && passwd -d boxp \
    && echo "boxp ALL=(ALL) NOPASSWD:ALL" > /etc/sudoers.d/boxp \
    && chmod 0440 /etc/sudoers.d/boxp \
    && install -d -m 0755 /run/sshd

ENV LANG=en_US.UTF-8 \
    LC_ALL=en_US.UTF-8 \
    CHROME_BIN=/usr/bin/chromium \
    PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH=/usr/bin/chromium \
    EDITOR=vim \
    VISUAL=vim \
    PATH=/home/boxp/.local/bin:/home/boxp/go/bin:/usr/local/bin:/usr/bin:/bin

COPY entrypoint.sh /usr/local/bin/codex-workspace-entrypoint
COPY even-terminal-log-redact.sh /usr/local/bin/even-terminal-log-redact
COPY even-terminal-config.sh /usr/local/bin/even-terminal-config
# BOXP-1071: every even-terminal command uses config.v2.json, so 0.20 never
# migrates the 0.10-era config.json that a revert to 0.10.5 needs.
COPY even-terminal-wrapper.sh /usr/local/libexec/even-terminal-wrapper
COPY aqua-shim.sh /usr/local/libexec/aqua-shim
RUN chmod 0755 /usr/local/libexec/aqua-shim \
    && for tool in shfmt shellcheck actionlint yq conftest; do ln -s /usr/local/libexec/aqua-shim "/usr/local/bin/$tool"; done \
    && aqua version
COPY dotfiles-sync.sh /opt/codex-workspace/dotfiles-sync.sh
COPY cron/ /opt/codex-workspace/cron/
# task_board_todos.bb refuses to update a ticket without `mv --exchange` (BOXP-408).
RUN mv --help | grep -q -- --exchange

COPY task-board/ /opt/codex-workspace/task-board/
COPY qwen-eval/ /opt/codex-workspace/qwen-eval/
COPY novel-board/ /opt/codex-workspace/novel-board/
COPY recurring-events/ /opt/codex-workspace/recurring-events/
COPY model-catalog.edn /opt/codex-workspace/model-catalog.edn
COPY novel-model-overrides.edn /opt/codex-workspace/novel-model-overrides.edn
RUN bb -e '(let [read-edn (comp clojure.edn/read-string slurp)] (prn (update (read-edn "/opt/codex-workspace/model-catalog.edn") :roles merge (read-edn "/opt/codex-workspace/novel-model-overrides.edn"))))' > /opt/codex-workspace/novel-model-catalog.edn
ENV CODEX_NOVEL_BOARD_MODEL_CATALOG=/opt/codex-workspace/novel-model-catalog.edn
COPY model-updates/ /opt/codex-workspace/model-updates/
COPY infra-diagram-refresh/ /opt/codex-workspace/infra-diagram-refresh/
COPY site-refresh/ /opt/codex-workspace/site-refresh/
COPY ci-inventory/ /opt/codex-workspace/ci-inventory/
COPY kohako-telop/ /opt/codex-workspace/kohako-telop/
COPY kohako-talk/ /opt/codex-workspace/kohako-talk/
# BOXP-1406: terminal client for Kohako. Devices run dist/kohako themselves; here it is for `kohako --verify`.
COPY kohako-cui/ /opt/codex-workspace/kohako-cui/
RUN ln -s /opt/codex-workspace/kohako-cui/kohako /usr/local/bin/kohako && kohako --help
COPY skills/ /opt/codex-workspace/skills/
# BOXP-634: Owner-only login page for the AI CLIs (codex-auth.b0xp.io).
COPY auth-gateway/ /opt/codex-workspace/auth-gateway/
RUN set -eux; \
    tmp="$(mktemp -d)"; \
    vendor=/opt/codex-workspace/auth-gateway/static/vendor; \
    curl --retry 5 --retry-all-errors --connect-timeout 30 --max-time 300 -fsSL \
      "https://registry.npmjs.org/@xterm/xterm/-/xterm-${XTERM_VERSION}.tgz" -o "$tmp/xterm.tgz"; \
    curl --retry 5 --retry-all-errors --connect-timeout 30 --max-time 300 -fsSL \
      "https://registry.npmjs.org/@xterm/addon-fit/-/addon-fit-${XTERM_ADDON_FIT_VERSION}.tgz" -o "$tmp/fit.tgz"; \
    echo "${XTERM_SHA512}  $tmp/xterm.tgz" | sha512sum -c -; \
    echo "${XTERM_ADDON_FIT_SHA512}  $tmp/fit.tgz" | sha512sum -c -; \
    mkdir -p "$vendor"; \
    tar -xzf "$tmp/xterm.tgz" -C "$tmp" package/lib/xterm.js package/css/xterm.css; \
    install -m 0644 "$tmp/package/lib/xterm.js" "$vendor/xterm.js"; \
    install -m 0644 "$tmp/package/css/xterm.css" "$vendor/xterm.css"; \
    rm -rf "$tmp/package"; \
    tar -xzf "$tmp/fit.tgz" -C "$tmp" package/lib/addon-fit.js; \
    install -m 0644 "$tmp/package/lib/addon-fit.js" "$vendor/addon-fit.js"; \
    chmod 0755 /opt/codex-workspace/auth-gateway/auth_gateway.bb; \
    rm -rf "$tmp"
RUN chmod 0755 /usr/local/bin/codex-workspace-entrypoint /usr/local/bin/even-terminal-log-redact /usr/local/bin/even-terminal-config /usr/local/libexec/even-terminal-wrapper \
    && test "$(npm root -g)" = /usr/lib/node_modules \
    && test "$(readlink -f /usr/bin/even-terminal)" = /usr/lib/node_modules/@evenrealities/even-terminal/dist/main.js \
    && ln -sfn /usr/local/libexec/even-terminal-wrapper /usr/bin/even-terminal \
    && test "$(command -v even-terminal)" = /usr/bin/even-terminal \
    && chmod 0755 /opt/codex-workspace/dotfiles-sync.sh \
    && find /opt/codex-workspace/cron -type f -name "*.sh" -exec chmod 0755 {} + \
    && find /opt/codex-workspace/cron -type f -name "*.bb" -exec chmod 0755 {} + \
    && find /opt/codex-workspace/task-board -type f -name "*.bb" -exec chmod 0755 {} + \
    && find /opt/codex-workspace/novel-board -type f -name "*.bb" -exec chmod 0755 {} + \
    && find /opt/codex-workspace/recurring-events -type f -name "*.bb" -exec chmod 0755 {} + \
    && find /opt/codex-workspace/model-updates -type f -name "*.bb" -exec chmod 0755 {} + \
    && find /opt/codex-workspace/site-refresh -type f -name "*.bb" -exec chmod 0755 {} + \
    && find /opt/codex-workspace/ci-inventory -type f -name "*.bb" -exec chmod 0755 {} + \
    && find /opt/codex-workspace/infra-diagram-refresh -type f \( -name "*.bb" -o -name "*.sh" \) -exec chmod 0755 {} +

EXPOSE 2222 3456
ENTRYPOINT ["/usr/local/bin/codex-workspace-entrypoint"]
