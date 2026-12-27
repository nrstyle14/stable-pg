# 백오피스 화면. 빌드한 정적 파일을 nginx로 내보낸다. TOKEN_DECIMALS는 서버와 같은 값을 빌드 인자로 준다(비어 있으면 빌드 실패).
FROM node:24-alpine AS build
WORKDIR /workspace
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
ARG TOKEN_DECIMALS
RUN TOKEN_DECIMALS="$TOKEN_DECIMALS" npm run build

FROM nginxinc/nginx-unprivileged:stable-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /workspace/dist /usr/share/nginx/html
