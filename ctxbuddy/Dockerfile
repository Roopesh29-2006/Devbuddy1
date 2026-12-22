# CTX//COMPILE — Adaptive Router & Context Compiler API (Node 22 Alpine)
FROM node:22-alpine

RUN apk add --no-cache git

WORKDIR /app

# Copy workspace manifests first for optimal Docker layer caching
COPY package.json package-lock.json tsconfig.base.json ./
COPY packages/compiler/package.json packages/compiler/tsconfig.json ./packages/compiler/
COPY packages/mcp-server/package.json packages/mcp-server/tsconfig.json ./packages/mcp-server/
COPY packages/router/package.json packages/router/tsconfig.json ./packages/router/
COPY packages/pr-bot/package.json packages/pr-bot/tsconfig.json ./packages/pr-bot/

RUN npm install --no-audit --no-fund

# Copy workspace source and ignore rules
COPY .ctxignore ./
COPY packages ./packages

# Build all workspace packages (@ctx-compile/compiler, mcp-server, router, pr-bot)
RUN npm run build && mkdir -p /data

ENV NODE_ENV=production
ENV PORT=4100
ENV HOST=0.0.0.0
ENV CTX_DB_PATH=/data/saas.sqlite
ENV CTX_WATCH=0

EXPOSE 4100

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD wget -qO- http://localhost:4100/health >/dev/null 2>&1 || exit 1

CMD ["node", "packages/router/dist/cli.js"]
