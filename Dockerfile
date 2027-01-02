# 部署镜像：先在仓根执行 mvn -B -DskipTests package 产出可执行 jar，
# 再 docker build --platform linux/amd64 -t <image>:<yyyymmdd>-<main sha> .
FROM --platform=linux/amd64 docker.m.daocloud.io/library/eclipse-temurin:17-jre-jammy
LABEL maintainer="zifang"
ENV TZ=Asia/Shanghai
WORKDIR /app
COPY z-search-admin/target/z-search-admin-*.jar /app/app.jar
EXPOSE 8891
ENV Z_SEARCH_DATA_DIR=/data/z-search
RUN mkdir -p /data/z-search
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
