# BOXP-920 TD-09（CD-08/CD-09）: golyat-3 の内蔵 GPU で Unity を描けるかを確かめる、隔離試験だけの検証用イメージ。
#
# - 本番イメージ vrchat-unity（sha-30de7ed）を digest で固定して FROM し、VirtualGL だけを足す。
#   本番イメージ・本番の unity-editor Deployment は変えない（このイメージは lolice の
#   vrchat-unity-gpu-trial 名前空間の Job だけが使う）。
# - Xvfb には Vulkan で画面を出せない（段階1 の Job で vk-xlib-present: no）。VirtualGL は GLX を
#   EGL（/dev/dri/renderD128）へ回して GPU で描き、結果を Xvfb の窓へ写すので、特権なしで実 GPU を使える。
# - プロジェクト・素材・ライセンス・ログイン情報は入れない（COPY/ADD なし）。
# 仕様: Obsidian vault Projects/vrchat-avatar-on-lolice/gpu-trial-spec.md §5。
FROM ghcr.io/boxp/arch/vrchat-unity:sha-30de7ed@sha256:69df23f6f70af491f3285affe529e162aaa534b087a47cfc0ea06a66237c0cc7

# VirtualGL 公式の deb（GitHub release 3.1.5）。sha256 は release の asset digest と一致を確認した値。
ARG VIRTUALGL_VERSION=3.1.5
ARG VIRTUALGL_SHA256=df3f7788ce41b182a47c0d298e5cd6d2d63579522cb41825970b7726e825485e

LABEL org.opencontainers.image.title="vrchat-unity-gpu-trial" \
      org.opencontainers.image.description="vrchat-unity + VirtualGL for the isolated golyat-3 iGPU trial (no project content)" \
      org.opencontainers.image.source="https://github.com/boxp/arch"

SHELL ["/bin/bash", "-o", "pipefail", "-c"]

USER root
RUN curl -fsSL -o /tmp/virtualgl.deb \
      "https://github.com/VirtualGL/virtualgl/releases/download/${VIRTUALGL_VERSION}/virtualgl_${VIRTUALGL_VERSION}_amd64.deb" \
    && echo "${VIRTUALGL_SHA256}  /tmp/virtualgl.deb" | sha256sum -c - \
    && apt-get update \
    && apt-get install -y --no-install-recommends /tmp/virtualgl.deb \
    && rm -f /tmp/virtualgl.deb \
    && rm -rf /var/lib/apt/lists/* \
    && test -x /opt/VirtualGL/bin/vglrun && test -x /opt/VirtualGL/bin/glxinfo

USER 1000:1000
WORKDIR /home/unity
