# BOXP-1036: web（nginx と画面・試作候補）だけのイメージ（ghcr.io/boxp/arch/kohako-studio-web）。BFF は bff/Dockerfile。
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

# 試作候補: candidates/fetch.sh が取り出した各版を /kohako/candidates/<id>/ 用に個別ビルドする。
FROM node:26-bookworm-slim@sha256:5df79989ed685e09f0a98019db4cebfb22fb9df1a53c0161664a011f7ff6b0f1 AS candidates-build
ARG REQUIRE_CANDIDATES=0
COPY --from=web-build /src/node_modules /deps/node_modules
COPY web/package-lock.json /deps/package-lock.json
COPY candidates/ /cand/
RUN REQUIRE_CANDIDATES=$REQUIRE_CANDIDATES sh /cand/build.sh /cand /deps /out

FROM node:26-bookworm-slim@sha256:5df79989ed685e09f0a98019db4cebfb22fb9df1a53c0161664a011f7ff6b0f1
RUN apt-get update && apt-get install -y --no-install-recommends nginx && rm -rf /var/lib/apt/lists/* && mkdir -p /tmp/nginx /srv/www/kohako && chown -R node:node /tmp/nginx /srv/www
COPY nginx.conf /etc/nginx/nginx.conf
COPY kohako-upstream.conf /etc/nginx/kohako-upstream.conf
COPY --from=web-build /src/dist/ /srv/www/kohako/
COPY --from=candidates-build /out/ /srv/www/kohako/candidates/
USER node
EXPOSE 8080
CMD ["nginx", "-g", "daemon off;"]
