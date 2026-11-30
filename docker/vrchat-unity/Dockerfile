# BOXP-865: VRChat アバター用の Unity Editor を lolice の中で画面付きで動かすイメージ。
#
# - 中身は Unity 2022.3.22f1（GameCI の windows-mono 版。Windows Build Support (Mono) 入り）と、
#   Xvfb / openbox / x11vnc / noVNC と、Unity Hub（ライセンス取得用、公式 deb を sha256 固定）だけ。
# - **アバターのプロジェクト・購入素材・ビルド成果物・ライセンス・ログイン情報はイメージに入れない。**
#   この Dockerfile にプロジェクトを COPY する行は無い。プロジェクトは lolice の PVC
#   （/work）、Unity/VRChat の認証状態は別の PVC（/home/unity）に置く。
# - 非 root（uid 1000）で動かす。/etc/machine-id は lolice の Deployment が HOME の PVC 上の
#   ファイルで上書きする（GameCI の base は全員共通の固定値を書いているため）。
FROM unityci/editor:ubuntu-2022.3.22f1-windows-mono-3.2.2@sha256:f4094f8a651b02ad731469d615afad1b6a04757305b703c9bb35a5886373f32b

ARG UNITYHUB_VERSION=4.0.2
ARG UNITYHUB_SHA256=ce784d80cce5117b387c96310d3322327a54d5e6fc4dba1c1874f179d341082c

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
      x11-utils \
      x11vnc \
      xdotool \
      xterm \
      xvfb \
    && ln -sf vnc.html /usr/share/novnc/index.html \
    && rm -rf /var/lib/apt/lists/*

# Unity Hub（native 版）。apt リポジトリは足さず、版と sha256 を固定した deb だけを入れる。
RUN echo "unityhub unityhub/add-apt-repo boolean false" | debconf-set-selections \
    && curl -fsSL -o /tmp/unityhub.deb \
      "https://hub.unity3d.com/linux/repos/deb/pool/main/u/unity/unityhub_amd64/UnityHubSetup-${UNITYHUB_VERSION}-amd64.deb" \
    && echo "${UNITYHUB_SHA256}  /tmp/unityhub.deb" | sha256sum -c - \
    && apt-get update \
    && apt-get install -y --no-install-recommends /tmp/unityhub.deb \
    && rm -f /tmp/unityhub.deb /etc/apt/sources.list.d/unityhub.* \
    && rm -rf /var/lib/apt/lists/* \
    && test -x /usr/lib/unityhub/unityhub

RUN groupadd --gid 1000 unity \
    && useradd --uid 1000 --gid 1000 --home-dir /home/unity --no-create-home --shell /bin/bash unity \
    && mkdir -p /home/unity /work \
    && chown unity:unity /home/unity /work

COPY rootfs/ /
RUN chmod 0755 /usr/local/bin/vrchat-unity-entrypoint /usr/local/bin/vrchat-unity-ops

ENV HOME=/home/unity \
    DISPLAY=:1 \
    UNITY_EDITOR=/opt/unity/Editor/Unity \
    VRCHAT_UNITY_WORK=/work \
    XDG_RUNTIME_DIR=/tmp/runtime-unity

USER 1000:1000
WORKDIR /home/unity

# 6080: noVNC（操作できる。cloudflared → Access を通った本人だけ）
# 6081: noVNC の閲覧専用（runner の画面確認用。キー・マウス入力を受け付けない）
EXPOSE 6080 6081

ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/vrchat-unity-entrypoint"]
