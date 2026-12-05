# BOXP-865: VRChat アバター用の Unity Editor を lolice の中で画面付きで動かすイメージ。
#
# - 中身は Unity 2022.3.22f1（GameCI の windows-mono 版。Windows Build Support (Mono) 入り）と、
#   Xvfb / openbox / x11vnc / noVNC と、Unity Hub 3.22.6（ライセンス取得用、公式 deb を sha256 固定）だけ。
# - **アバターのプロジェクト・購入素材・ビルド成果物・ライセンス・ログイン情報はイメージに入れない。**
#   この Dockerfile にプロジェクトを COPY する行は無い。プロジェクトは lolice の PVC
#   （/work）、Unity/VRChat の認証状態は別の PVC（/home/unity）に置く。
# - 非 root（uid 1000）で動かす。/etc/machine-id は lolice の Deployment が HOME の PVC 上の
#   ファイルで上書きする（GameCI の base は全員共通の固定値を書いているため）。
FROM unityci/editor:ubuntu-2022.3.22f1-windows-mono-3.2.2@sha256:f4094f8a651b02ad731469d615afad1b6a04757305b703c9bb35a5886373f32b

# 4.x（GPUI ネイティブ版）は Xvfb + llvmpipe で窓が黒いまま描画されなかった（BOXP-865 のローカル検証）。
# 描画できた Electron 版の最終 3.22.6 に固定する。
ARG UNITYHUB_VERSION=3.22.6
ARG UNITYHUB_SHA256=f16b3441c6a5062245eef490415102b65d2034c491658f0b54b96cbba081f768

# Hub 3.x の Sign in は「外部ブラウザで Unity ID のページを開き、終わると unityhub:// で Hub に戻る」方式。
# ブラウザが無いと xdg-open が失敗し「Signing in...」のまま止まる（BOXP-865 TD-02 で再現）。
# Ubuntu 22.04 の firefox は snap なので、Mozilla 公式の ESR tarball を版と sha256 で固定して入れる。
ARG FIREFOX_VERSION=153.8.0esr
ARG FIREFOX_SHA256=fd891ec2b4f8bfce970a82f6c6eb4de7395f4bcbd97c83c7aee6d11db7a98419

# Unity 公式の CLI（unity-cli）。BOXP-865 TD-05（Owner 選択 A）でイメージに入れるだけ。
# runner はこの CLI でサインイン・Editor 操作・ビルドをしない（チケットの CD-01/CD-02）。使うのは Owner 本人。
# 公式 apt（hub.unity3d.com、suite unstable）の 1.1.0 の deb を sha256 固定で入れる。sha256 は
# Unity の鍵（A08C A7CD 4D00 6A41 28EC 2850 BE3E 6EA5 34E8 243F）で署名された InRelease → Packages の値。
ARG UNITY_CLI_VERSION=1.1.0
ARG UNITY_CLI_SHA256=191c017cc52d11dcf0b02a5aa01b206f7da69358c1a372fcc2790e31719497ec

# BOXP-920 CD-11: Editor の描画を実 GPU（golyat-3 の内蔵 GPU）で行うための VirtualGL。Xvfb には Vulkan で画面を出せず
# （隔離試験の段階1）、llvmpipe では UI Toolkit（ツールバー・VRChat SDK パネル）が描かれなかった。VirtualGL は GLX を
# EGL（/dev/dri）で GPU に描かせ Xvfb の窓へ写すので、特権なしで GPU を使える（段階2b で ADL-N・GL 4.6 Core を確認）。
# 公式 GitHub release 3.1.5 の deb。sha256 は release の asset digest と一致を確認した値。
ARG VIRTUALGL_VERSION=3.1.5
ARG VIRTUALGL_SHA256=df3f7788ce41b182a47c0d298e5cd6d2d63579522cb41825970b7726e825485e

LABEL org.opencontainers.image.title="vrchat-unity" \
      org.opencontainers.image.description="Unity 2022.3.22f1 + Unity Hub on Xvfb/noVNC for lolice vrchat-unity (no project content)" \
      org.opencontainers.image.source="https://github.com/boxp/arch"

ENV DEBIAN_FRONTEND=noninteractive

SHELL ["/bin/bash", "-o", "pipefail", "-c"]

# 画面まわり（Xvfb + openbox + x11vnc + noVNC）と、Editor の描画（mesa の llvmpipe）、
# 日本語ファイル名を表示するフォント、supervisord / tini。
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
      ca-certificates \
      curl \
      dbus-x11 \
      fonts-dejavu-core \
      fonts-noto-cjk \
      gnome-keyring \
      libsecret-1-0 \
      jq \
      libgl1 \
      libgl1-mesa-dri \
      libglu1-mesa \
      libvulkan1 \
      mesa-vulkan-drivers \
      novnc \
      openbox \
      procps \
      python3-websockify \
      supervisor \
      tini \
      unzip \
      xdg-utils \
      xz-utils \
      libdbus-glib-1-2 \
      libasound2 \
      libpci3 \
      x11-utils \
      x11vnc \
      xdotool \
      xterm \
      xvfb \
    && ln -sf vnc.html /usr/share/novnc/index.html \
    && rm -rf /var/lib/apt/lists/*

# Unity Hub（Electron 版）。apt リポジトリは足さず、版と sha256 を固定した deb だけを入れる。
RUN echo "unityhub unityhub/add-apt-repo boolean false" | debconf-set-selections \
    && curl -fsSL -o /tmp/unityhub.deb \
      "https://hub.unity3d.com/linux/repos/deb/pool/main/u/unity/unityhub_amd64/UnityHubSetup-${UNITYHUB_VERSION}-amd64.deb" \
    && echo "${UNITYHUB_SHA256}  /tmp/unityhub.deb" | sha256sum -c - \
    && apt-get update \
    && apt-get install -y --no-install-recommends /tmp/unityhub.deb \
    && rm -f /tmp/unityhub.deb /etc/apt/sources.list.d/unityhub.* \
    && rm -rf /var/lib/apt/lists/* \
    && test -x /usr/bin/unityhub \
    && sed -i "s|^Exec=.*|Exec=/usr/local/bin/vrchat-unity-vgl /usr/bin/unityhub --no-sandbox --disable-gpu %U|" /usr/share/applications/unityhub.desktop \
    && grep -qx "Exec=/usr/local/bin/vrchat-unity-vgl /usr/bin/unityhub --no-sandbox --disable-gpu %U" /usr/share/applications/unityhub.desktop

# Sign in 用のブラウザ（Firefox ESR、日本語版）。ログインは Owner が noVNC で行う。
# 既定ブラウザと unityhub:// の受け手は /etc/xdg/mimeapps.list（rootfs）で決める。
RUN curl -fsSL -o /tmp/firefox.tar.xz \
      "https://ftp.mozilla.org/pub/firefox/releases/${FIREFOX_VERSION}/linux-x86_64/ja/firefox-${FIREFOX_VERSION}.tar.xz" \
    && echo "${FIREFOX_SHA256}  /tmp/firefox.tar.xz" | sha256sum -c - \
    && tar -xJf /tmp/firefox.tar.xz -C /opt \
    && rm -f /tmp/firefox.tar.xz \
    && /opt/firefox/firefox --version

# VirtualGL（上の ARG の説明）。Hub は rootfs の vrchat-unity-vgl 経由で起動する（GPU が無い Pod では素のまま）。
RUN curl -fsSL -o /tmp/virtualgl.deb \
      "https://github.com/VirtualGL/virtualgl/releases/download/${VIRTUALGL_VERSION}/virtualgl_${VIRTUALGL_VERSION}_amd64.deb" \
    && echo "${VIRTUALGL_SHA256}  /tmp/virtualgl.deb" | sha256sum -c - \
    && apt-get update \
    && apt-get install -y --no-install-recommends /tmp/virtualgl.deb \
    && rm -f /tmp/virtualgl.deb \
    && rm -rf /var/lib/apt/lists/* \
    && test -x /opt/VirtualGL/bin/vglrun && test -x /opt/VirtualGL/bin/glxinfo

# Unity CLI。postinst は apt の更新元（unity-cli.sources）を足すので、Hub と同じく消して版を固定する。
# UNITY_CLI_SKIP_SETUP=1 で AI クライアント向けの自動設定（install.sh 相当）をしない。
# auth-broker（systemd / polkit）はコンテナに無いので動かない（CLI は per-user の扱いになる）。
RUN curl -fsSL -o /tmp/unity-cli.deb \
      "https://hub.unity3d.com/linux/repos/deb/pool/main/u/unity-cli/unity-cli_amd64/unity-cli_${UNITY_CLI_VERSION}_amd64.deb" \
    && echo "${UNITY_CLI_SHA256}  /tmp/unity-cli.deb" | sha256sum -c - \
    && apt-get update \
    && UNITY_CLI_SKIP_SETUP=1 apt-get install -y --no-install-recommends /tmp/unity-cli.deb \
    && rm -f /tmp/unity-cli.deb /etc/apt/sources.list.d/unity-cli.* \
    && rm -rf /var/lib/apt/lists/* \
    && test "$(dpkg-query -W -f='${Version}' unity-cli)" = "${UNITY_CLI_VERSION}" \
    && ! ls /etc/apt/sources.list.d/ | grep -qi unity
RUN groupadd --gid 1000 unity \
    && useradd --uid 1000 --gid 1000 --home-dir /home/unity --no-create-home --shell /bin/bash unity \
    && mkdir -p /home/unity /work \
    && chown unity:unity /home/unity /work

COPY rootfs/ /
# Sign in 用の Firefox は VirtualGL を外して起動する（Hub から LD_PRELOAD を引き継がないように）。
RUN chmod 0755 /usr/local/bin/vrchat-unity-entrypoint /usr/local/bin/vrchat-unity-ops \
      /usr/local/bin/vrchat-unity-vgl /usr/local/libexec/firefox-novgl \
    && ln -sfn /usr/local/libexec/firefox-novgl /usr/local/bin/firefox

ENV HOME=/home/unity \
    DISPLAY=:1 \
    UNITY_EDITOR=/opt/unity/Editor/Unity \
    VRCHAT_UNITY_WORK=/work \
    BROWSER=/usr/local/bin/firefox \
    XDG_RUNTIME_DIR=/tmp/runtime-unity

# Unity CLI の送信を止める（起動ごとの匿名の利用回数送信・クラッシュ報告・更新確認・AI 向けの案内）。
# Pod の egress は 443 が開いているので、イメージの既定にしておく（noVNC の端末から使うときも効く）。
ENV DO_NOT_TRACK=1 \
    UNITY_NO_CLI_INVOKED_TELEMETRY=1 \
    UNITY_NO_CRASH_REPORT=1 \
    UNITY_NO_UPDATE_CHECK=1 \
    UGS_CLI_TELEMETRY_DISABLED=1 \
    UNITY_NO_AGENT_HINTS=1 \
    UNITY_CLI_SKIP_SETUP=1

USER 1000:1000
WORKDIR /home/unity

# 6080: noVNC（操作できる。cloudflared → Access を通った本人だけ）
# 6081: noVNC の閲覧専用（runner の画面確認用。キー・マウス入力・クリップボードを受け付けない）
EXPOSE 6080 6081

ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/vrchat-unity-entrypoint"]
