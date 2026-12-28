# BOXP-1036: web（nginx と画面・試作候補）だけのイメージ（ghcr.io/boxp/arch/kohako-studio-web）。BFF は bff/Dockerfile。
# BOXP-1422: 重い素材は画面と別の層（COPY --link）に置き、中身が同じなら digest を変えない。
# 画面を直すたびにノードが約 750 MB を取り直さないため（Projects/kohako-home/image-split-spec.md）。
FROM node:26-bookworm-slim@sha256:5df79989ed685e09f0a98019db4cebfb22fb9df1a53c0161664a011f7ff6b0f1 AS live2d-assets
COPY ci/stable-mtime.sh /usr/local/bin/stable-mtime
COPY web/public/kohako/live2d/ /models/srv/www/kohako/kohako/live2d/
RUN mkdir -p /compare/srv/www/kohako/kohako/live2d \
  && mv /models/srv/www/kohako/kohako/live2d/compare /compare/srv/www/kohako/kohako/live2d/ \
  && stable-mtime /models /compare

FROM node:26-bookworm-slim@sha256:5df79989ed685e09f0a98019db4cebfb22fb9df1a53c0161664a011f7ff6b0f1 AS web-build
WORKDIR /src
COPY web/package*.json ./
RUN npm ci
COPY web/ ./
# web のテスト (dolls.test.ts) は ../nginx.conf の旧い人形名の表を突き合わせる。/src の一つ上に置く (BOXP-793)
COPY nginx.conf /nginx.conf
# BOXP-1046: 相談の決まりの試験 (src/home/consult-rule.test.ts) は画面の純関数と本物の BFF の note-chat を同じ並びで通す。
# BFF イメージの文脈は bff/ だけなので、この試験は web 側で /bff/src を読んで走らせる（読むだけ）
COPY bff/src/ /bff/src/
RUN npm run typecheck && npm run check && npm test && npm run build
# BOXP-1320 / BOXP-1388: 端末で合成する試用声 chibi-tts のモデル（int4 2 本と辞書、計約 10 MB）と、端末で認識する chibi-asr のモデル（int8、約 30 MB）を /kohako/chibi/ へ同梱する。
# chibi-runtime の catalog が固定する revision から取り、サイズと SHA-256 が合わなければビルドを失敗させる。
# 候補の動画と合わせて画面とは別の層にし、live2d は live2d-assets の層を使う（BOXP-1422）。
COPY ci/stable-mtime.sh /usr/local/bin/stable-mtime
RUN node scripts/fetch-chibi-models.mjs /media/srv/www/kohako/chibi \
  && mkdir -p /media/srv/www/kohako/kohako \
  && mv dist/kohako/candidate-videos /media/srv/www/kohako/kohako/ \
  && rm -r dist/kohako/live2d \
  && stable-mtime /media

# 試作候補: candidates/fetch.sh が取り出した各版を /kohako/candidates/<id>/ 用に個別ビルドする。
FROM node:26-bookworm-slim@sha256:5df79989ed685e09f0a98019db4cebfb22fb9df1a53c0161664a011f7ff6b0f1 AS candidates-build
ARG REQUIRE_CANDIDATES=0
COPY --from=web-build /src/node_modules /deps/node_modules
COPY web/package-lock.json /deps/package-lock.json
COPY candidates/ /cand/
COPY ci/stable-mtime.sh /usr/local/bin/stable-mtime
RUN REQUIRE_CANDIDATES=$REQUIRE_CANDIDATES sh /cand/build.sh /cand /deps /out/srv/www/kohako/candidates && stable-mtime /out

FROM node:26-bookworm-slim@sha256:5df79989ed685e09f0a98019db4cebfb22fb9df1a53c0161664a011f7ff6b0f1
RUN apt-get update && apt-get install -y --no-install-recommends nginx && rm -rf /var/lib/apt/lists/* && mkdir -p /tmp/nginx /srv/www/kohako && chown -R node:node /tmp/nginx /srv/www
# 変わりにくい順。--link の層は下の層が変わっても作り直されない。
COPY --link --from=live2d-assets /compare/ /
COPY --link --from=live2d-assets /models/ /
COPY --link --from=web-build /media/ /
COPY --link --from=candidates-build /out/ /
COPY nginx.conf /etc/nginx/nginx.conf
COPY kohako-upstream.conf /etc/nginx/kohako-upstream.conf
COPY --from=web-build /src/dist/ /srv/www/kohako/
USER node
EXPOSE 8080
CMD ["nginx", "-g", "daemon off;"]
