# RelayOps 화면(Next.js) 이미지.
# /backend 경로 전달 대상(RELAYOPS_BACKEND_URL)은 빌드할 때 정해지므로 빌드 인자로 받는다.
FROM node:22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
ARG RELAYOPS_BACKEND_URL=http://backend:8080
ENV RELAYOPS_BACKEND_URL=$RELAYOPS_BACKEND_URL NEXT_TELEMETRY_DISABLED=1
RUN npm run build

FROM node:22-alpine
WORKDIR /app
ENV NODE_ENV=production NEXT_TELEMETRY_DISABLED=1
COPY --from=build /app/package.json /app/package-lock.json ./
RUN npm ci --omit=dev && npm cache clean --force
COPY --from=build /app/.next ./.next
COPY --from=build /app/next.config.ts ./next.config.ts
# 정적 파일(마스코트 그림·글꼴)은 .next 밖 public/에 있어 따로 넣는다(빠지면 화면 그림·글꼴이 404)
COPY --from=build /app/public ./public
USER node
EXPOSE 3000
CMD ["npx", "next", "start", "-p", "3000", "-H", "0.0.0.0"]
