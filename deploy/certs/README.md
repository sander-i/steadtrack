# TLS 证书目录

将证书放在本目录，`docker-compose.yml` 会以只读方式挂载到 nginx 容器的
`/etc/nginx/certs`。`deploy/nginx/conf.d/steadtrack.conf` 固定引用以下文件名：

| 文件 | 内容 |
|---|---|
| `fullchain.pem` | 服务器证书 + 中间证书链 |
| `privkey.pem` | 私钥（严禁入库） |

## 本地自签（仅开发 / P0 验收）

```bash
cd deploy/certs
openssl req -x509 -nodes -newkey rsa:2048 -days 365 \
  -keyout privkey.pem -out fullchain.pem \
  -subj "/CN=localhost"
```

浏览器会提示证书不受信任；命令行验证用 `curl -k`。

## 生产

使用受信任 CA 签发的证书，保持上述文件名不变；私钥权限建议 `chmod 600`。

`.gitignore` 已排除本目录下的证书文件（仅保留 `.gitkeep` 与本 README），并在
全局忽略 `*.pem`、`*.key`、`*.crt`、`*.p12`、`*.pfx`。**任何私钥都不得提交。**