# P0 前端镜像：多阶段构建，node 构建 dist → nginx 托管静态文件。
# nginx 配置由根 docker-compose 挂载覆盖，镜像内保留默认即可。
FROM node:22-alpine AS build
WORKDIR /app
COPY package*.json ./
RUN npm ci
COPY . .
RUN npm run build

FROM nginx:1.27-alpine
COPY --from=build /app/dist /usr/share/nginx/html