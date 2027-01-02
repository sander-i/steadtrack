# syntax=docker/dockerfile:1

# ---------- build ----------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

# 配置阿里云 Maven 镜像源，避免直连 Maven Central 超时
RUN mkdir -p /root/.m2 && cat > /root/.m2/settings.xml <<'EOF'
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"
          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.0.0 https://maven.apache.org/xsd/settings.xml">
  <mirrors>
    <mirror>
      <id>aliyun-central</id>
      <mirrorOf>central</mirrorOf>
      <name>Aliyun Maven Central Mirror</name>
      <url>https://maven.aliyun.com/repository/public</url>
    </mirror>
  </mirrors>
</settings>
EOF

# 拷贝多模块 Maven 工程定义与源码，使用独立 BuildKit cache mount 直接打包
COPY pom.xml ./
COPY steadtrack-common ./steadtrack-common
COPY steadtrack-integration-spi ./steadtrack-integration-spi
COPY steadtrack-integration-core ./steadtrack-integration-core
COPY steadtrack-execution ./steadtrack-execution
COPY steadtrack-platform ./steadtrack-platform
COPY providers ./providers
COPY steadtrack-bootstrap ./steadtrack-bootstrap
RUN --mount=type=cache,id=steadtrack-m2-v2,target=/root/.m2/repository \
    mvn -B -Dmaven.wagon.http.retryHandler.count=3 -DskipTests package

# ---------- runtime ----------
FROM eclipse-temurin:21-jre-alpine

ENV TZ=Asia/Shanghai \
    STEADTRACK_PLUGINS_DIR=/app/plugins \
    JAVA_TOOL_OPTIONS="-Duser.timezone=Asia/Shanghai -XX:MaxRAMPercentage=75"

WORKDIR /app

RUN addgroup -S steadtrack && adduser -S steadtrack -G steadtrack \
    && mkdir -p /app/plugins \
    && chown -R steadtrack:steadtrack /app/plugins
COPY --from=build /build/steadtrack-bootstrap/target/steadtrack-api.jar /app/app.jar
USER steadtrack

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
