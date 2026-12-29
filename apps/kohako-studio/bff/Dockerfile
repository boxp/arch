# BOXP-1036: BFF だけのイメージ（ghcr.io/boxp/arch/kohako-studio-bff）。context は apps/kohako-studio/bff。
# 中身は bff/ だけから決まり、CI は bff/ の git tree hash が変わった時だけ作り直す（web だけの変更で BFF を止めない）。
FROM node:26-bookworm-slim@sha256:5df79989ed685e09f0a98019db4cebfb22fb9df1a53c0161664a011f7ff6b0f1 AS bff-build
WORKDIR /src
COPY package*.json ./
RUN npm ci
COPY . ./
RUN npm run typecheck && npm run check && npm test && npm run build

# BOXP-501: runtime dependencies only (web-push), without the test/typecheck toolchain.
FROM node:26-bookworm-slim@sha256:5df79989ed685e09f0a98019db4cebfb22fb9df1a53c0161664a011f7ff6b0f1 AS bff-deps
WORKDIR /src
COPY package*.json ./
# BOXP-1422: 依存が同じなら層の digest を変えない（BFF は止めてから入れ替わるので、取得を小さく保つ）。
RUN npm ci --omit=dev && find node_modules -exec touch -h -d @1000000000 {} + \
  && mkdir -p /out/srv/bff && mv node_modules /out/srv/bff/ && touch -d @1000000000 /out /out/srv /out/srv/bff

FROM node:26-bookworm-slim@sha256:5df79989ed685e09f0a98019db4cebfb22fb9df1a53c0161664a011f7ff6b0f1
COPY --link --from=bff-deps /out/ /
COPY --from=bff-build /src/dist/ /srv/bff/
COPY package.json /srv/bff/package.json
USER node
EXPOSE 8787
CMD ["node", "/srv/bff/server.js"]
